package com.kevinherron.mtconnect;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Thread-safe HTTP client for one MTConnect agent. A base URI may include a gateway path prefix.
 * Use try-with-resources to release outstanding requests and subscriptions.
 */
public final class MtConnectClient implements AutoCloseable {
  private final PollingService polling;

  private final URI base;
  private final HttpClient http;
  private final Map<String, String> headers;
  private final Duration timeout;
  private final int maxBytes;
  private final Consumer<Exchange> releaseExchange = this::release;
  private final Set<Exchange> exchanges = new HashSet<>();
  private final Set<AgentSubscription> subscriptions = new HashSet<>();
  private boolean closed;

  PollingService polling() {
    return polling;
  }

  private MtConnectClient(Builder builder) {
    polling = builder.polling == null ? PollingService.Defaults.INSTANCE : builder.polling;
    base = builder.base;
    timeout = builder.timeout;
    http =
        builder.http != null
            ? builder.http
            : HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build();
    headers = Map.copyOf(builder.headers);
    maxBytes = builder.maxBytes;
  }

  /**
   * Configure an agent by its HTTP(S) base URI, without an operation, credentials, query or
   * fragment. The default client uses HTTP/1.1, a 30-second timeout and a 32 MiB decoded document
   * limit.
   */
  public static Builder builder(URI base) {
    return new Builder(base);
  }

  public Devices probe() throws IOException {
    return probe(Query.empty());
  }

  /** Read the device hierarchy and data item declarations for the selected devices. */
  public Devices probe(Query query) throws IOException {
    return get("probe", query, Devices.class);
  }

  public Streams current() throws IOException {
    return current(Query.empty());
  }

  /** Read a snapshot of the latest observations, optionally as of a specific sequence. */
  public Streams current(Query query) throws IOException {
    return get("current", query, Streams.class);
  }

  public Streams sample() throws IOException {
    return sample(Query.empty());
  }

  /** Request a sample window relative to {@code from}. See {@link Query#count(long)}. */
  public Streams sample(BigInteger from, int count) throws IOException {
    return sample(Query.empty().from(from).count(count));
  }

  /**
   * Read a window in ascending sequence order. When paging forward, use {@link
   * Header#nextSequence()} as the next cursor even if filtering returned no observations.
   */
  public Streams sample(Query query) throws IOException {
    return get("sample", query, Streams.class);
  }

  /** Incremental current in wire order. See {@link MtConnectXml#readObservations}. */
  public Header readCurrent(Query query, Consumer<Observation> consumer) throws IOException {
    return readObservations("current", query, consumer);
  }

  /** Incremental sample in wire order. See {@link MtConnectXml#readObservations}. */
  public Header readSample(Query query, Consumer<Observation> consumer) throws IOException {
    return readObservations("sample", query, consumer);
  }

  public Assets assets() throws IOException {
    return assets(Query.empty());
  }

  public Assets assets(int count) throws IOException {
    return assets(Query.empty().count(count));
  }

  /**
   * Read an inventory page or fetch specific assets with {@link Query#assetIds(String...)}. A
   * missing ID in a partial inventory does not establish removal.
   */
  public Assets assets(Query query) throws IOException {
    return get("assets", query, Assets.class);
  }

  /**
   * Fetch one inventory on the shared polling service. The callback receives either the decoded
   * inventory or a failure. Closing the returned handle cancels this request only.
   */
  public AgentSubscription assetsAsync(int count, BiConsumer<Assets, IOException> callback) {
    return request(
        "assets", Query.empty().count(count), Assets.class, polling.inventories, callback);
  }

  <T extends MtConnectDocument> AgentSubscription request(
      String operation,
      Query query,
      Class<T> type,
      PollingService.Queue queue,
      BiConsumer<T, IOException> callback) {
    var call =
        new AsyncRequest<>(
            this,
            request(query.uri(base, operation, false)),
            type,
            queue,
            new ResponseBuffer(polling, maxBytes, timeout.toMillis()),
            Objects.requireNonNull(callback));
    synchronized (this) {
      if (closed) throw new IllegalStateException("Client closed");
      subscriptions.add(call);
    }
    call.submit();
    return call;
  }

  /** Open a multipart snapshot stream. The caller closes the stream and handles reconnection. */
  public ResponseStream streamCurrent(Query query) throws IOException {
    return stream("current", query);
  }

  /**
   * Open a multipart sample stream. The caller manages the cursor, reconnection and closure. For
   * automatic recovery across all devices, use {@link #followStream}.
   */
  public ResponseStream streamSample(Query query) throws IOException {
    return stream("sample", query);
  }

  /** Synchronize with probe and current, then poll from nextSequence with automatic recovery. */
  public AgentSubscription follow(Duration pollInterval, AgentListener listener) {
    return follow(pollInterval, Duration.ofMinutes(1), listener);
  }

  /** The additional probe interval detects model changes on agents lacking a change timestamp. */
  public AgentSubscription follow(
      Duration pollInterval, Duration probeInterval, AgentListener listener) {
    return start(new Follower(this, pollInterval, null, probeInterval, listener));
  }

  /**
   * Follow all devices over a multipart sample stream, including heartbeats. The per-document
   * timeout must allow for the heartbeat and network latency.
   */
  public AgentSubscription followStream(
      Duration interval, Duration heartbeat, AgentListener listener) {
    Query.empty().interval(interval).heartbeat(heartbeat);
    return start(new Follower(this, interval, heartbeat, Duration.ofMinutes(1), listener));
  }

  private synchronized AgentSubscription start(Follower follower) {
    if (closed) {
      throw new IllegalStateException("Client closed");
    }
    subscriptions.add(follower);
    follower.start();
    return follower;
  }

  synchronized void release(AgentSubscription follower) {
    subscriptions.remove(follower);
  }

  private Header readObservations(String operation, Query query, Consumer<Observation> consumer)
      throws IOException {
    Objects.requireNonNull(consumer);
    try (var call = open(query.uri(base, operation, false))) {
      var response = call.response();
      return call.read(
          () -> {
            if (response.statusCode() != 200) {
              return decode(call, response, Streams.class).header();
            }
            var document = MtConnectXml.decode(call.body(response), maxBytes, consumer);
            return expect(document, response.statusCode(), Streams.class).header();
          });
    }
  }

  private <T extends MtConnectDocument> T get(String operation, Query query, Class<T> type)
      throws IOException {
    try (var call = open(query.uri(base, operation, false))) {
      var response = call.response();
      return call.read(() -> decode(call, response, type));
    }
  }

  private <T extends MtConnectDocument> T decode(
      Exchange call, HttpResponse<InputStream> response, Class<T> type) throws IOException {
    return parse(() -> call.body(response), response.statusCode(), type);
  }

  CompletableFuture<HttpResponse<Void>> send(HttpRequest request, ResponseBuffer buffer) {
    return http.sendAsync(request, buffer);
  }

  <T extends MtConnectDocument> T decode(
      HttpResponse<Void> response, ResponseBuffer buffer, Class<T> type) throws IOException {
    buffer.checkDeadline();
    T document = parse(() -> Exchange.decode(response, buffer.open()), response.statusCode(), type);
    buffer.checkDeadline();
    return document;
  }

  private <T extends MtConnectDocument> T parse(
      Exchange.Read<InputStream> source, int status, Class<T> type) throws IOException {
    MtConnectDocument document;
    try (var body = source.get()) {
      document = MtConnectXml.parse(body, maxBytes);
    } catch (IOException e) {
      if (status != 200) {
        throw new AgentException(status, null, e);
      }
      throw e;
    }
    return expect(document, status, type);
  }

  private static <T extends MtConnectDocument> T expect(
      MtConnectDocument document, int status, Class<T> type) throws IOException {
    if (document instanceof Errors errors) {
      throw new AgentException(status, errors, null);
    }
    if (status != 200) {
      throw new AgentException(status, null, null);
    }
    if (!type.isInstance(document)) {
      throw new MtConnectParseException(
          "Expected " + type.getSimpleName() + ", received " + document.element().name());
    }
    return type.cast(document);
  }

  private ResponseStream stream(String operation, Query query) throws IOException {
    var call = open(query.uri(base, operation, true));
    try {
      var response = call.response();
      String contentType = response.headers().firstValue("Content-Type").orElse("");
      if (response.statusCode() != 200
          || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
        call.read(() -> decode(call, response, Streams.class));
        throw new MtConnectParseException("Expected multipart response");
      }
      var reader = call.read(() -> new MultipartReader(call.body(response), contentType, maxBytes));
      return new ResponseStream() {
        @Override
        public Streams read() throws IOException {
          try {
            return call.read(() -> expect(reader.next(), response.statusCode(), Streams.class));
          } catch (IOException e) {
            close();
            throw e;
          }
        }

        @Override
        public void close() {
          call.close();
        }
      };
    } catch (IOException | RuntimeException e) {
      call.close();
      throw e;
    }
  }

  private HttpRequest request(URI uri) {
    var request = HttpRequest.newBuilder(uri).GET().timeout(timeout);
    headers.forEach(request::header);
    return request.build();
  }

  private Exchange open(URI uri) throws IOException {
    synchronized (this) {
      if (closed) {
        throw new IOException("Client closed");
      }
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedIOException("Request interrupted");
    }

    var pending = http.sendAsync(request(uri), HttpResponse.BodyHandlers.ofInputStream());
    var call = new Exchange(pending, releaseExchange, polling.timer, timeout.toMillis());

    boolean accepted;
    boolean interrupted = false;
    synchronized (this) {
      if (closed) {
        accepted = false;
      } else if (Thread.currentThread().isInterrupted()) {
        interrupted = true;
        accepted = false;
      } else {
        exchanges.add(call);
        accepted = true;
      }
    }
    if (!accepted) {
      call.close();
      if (interrupted) {
        throw new InterruptedIOException("Request interrupted");
      }
      throw new IOException("Client closed");
    }
    return call;
  }

  // A JDK HTTP response InputStream can remain blocked after Thread.interrupt().
  // Explicitly close only the exchanges initiated by this subscription's dedicated worker.
  void cancelRequests(Thread worker) {
    List<Exchange> active = null;
    synchronized (this) {
      for (Exchange call : exchanges) {
        if (call.ownedBy(worker)) {
          if (active == null) {
            active = new ArrayList<>();
          }
          active.add(call);
        }
      }
    }
    if (active != null) {
      for (int i = 0; i < active.size(); i++) {
        active.get(i).close();
      }
    }
  }

  private synchronized void release(Exchange call) {
    exchanges.remove(call);
  }

  /** Cancels requests, streams and subscriptions. An injected HttpClient remains caller-owned. */
  @Override
  public void close() {
    Set<AgentSubscription> subscriptions;
    Set<Exchange> active;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      subscriptions = Set.copyOf(this.subscriptions);
      this.subscriptions.clear();
      active = Set.copyOf(exchanges);
    }
    subscriptions.forEach(AgentSubscription::close);
    active.forEach(Exchange::close);
  }

  public static final class Builder {
    private final URI base;
    private final Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private HttpClient http;
    private PollingService polling;
    private Duration timeout = Duration.ofSeconds(30);
    private int maxBytes = MtConnectXml.DEFAULT_MAX_BYTES;

    private Builder(URI base) {
      if (base.getHost() == null
          || !("http".equalsIgnoreCase(base.getScheme())
              || "https".equalsIgnoreCase(base.getScheme()))
          || base.getUserInfo() != null
          || base.getRawQuery() != null
          || base.getRawFragment() != null) {
        throw new IllegalArgumentException(
            "Expected HTTP(S) base URI without credentials, query or fragment");
      }
      this.base = base;
      headers.put("Accept", "application/xml, text/xml");
      headers.put("Accept-Encoding", "gzip, deflate");
    }

    /** Borrow a shared polling service for finite requests and HTTP deadlines. */
    public Builder pollingService(PollingService service) {
      polling = Objects.requireNonNull(service);
      return this;
    }

    /** Supply a reusable JDK client for custom TLS, proxy, authenticator or networking settings. */
    public Builder httpClient(HttpClient http) {
      this.http = Objects.requireNonNull(http);
      return this;
    }

    /**
     * Set or replace a header for every request. Use HTTPS for credentials. This builder does not
     * enforce transport security for custom headers.
     */
    public Builder header(String name, String value) {
      try {
        HttpRequest.newBuilder().header(name, value);
      } catch (IllegalArgumentException e) {
        // Some JDKs echo malformed values in the exception, including authorization secrets.
        throw new IllegalArgumentException("Invalid HTTP header name or value");
      }
      headers.put(name, value);
      return this;
    }

    /** Maximum time to receive headers and, independently, each document or multipart part. */
    public Builder timeout(Duration timeout) {
      if (timeout.toMillis() <= 0) {
        throw new IllegalArgumentException("timeout must be at least 1 ms");
      }
      this.timeout = timeout;
      return this;
    }

    /**
     * Limit decoded bytes per document. The limit applies separately to each multipart body part.
     */
    public Builder maxDocumentBytes(int maxBytes) {
      if (maxBytes <= 0) {
        throw new IllegalArgumentException("maxBytes must be positive");
      }
      this.maxBytes = maxBytes;
      return this;
    }

    public MtConnectClient build() {
      return new MtConnectClient(this);
    }
  }
}
