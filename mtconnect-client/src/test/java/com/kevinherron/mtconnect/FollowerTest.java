package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static com.kevinherron.mtconnect.TestAgent.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.EOFException;
import java.io.IOException;
import java.math.BigInteger;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(15)
class FollowerTest {
  private static final Duration POLL = Duration.ofMillis(10);
  private static final String CURRENT = page(2, 1, position(1));

  @Test
  void missingAtStartupAndReconnectAfterServerFailure() throws Exception {
    var calls = new AtomicInteger();
    var events = new Recorder();
    try (var agent =
            new TestAgent(
                exchange -> {
                  int request = calls.getAndIncrement();
                  if (request == 0 || request == 3) {
                    send(exchange, 503, "Service unavailable");
                  } else {
                    send(
                        exchange,
                        200,
                        switch (exchange.getRequestURI().getPath()) {
                          case "/gateway/probe" -> PROBE;
                          case "/gateway/current" -> CURRENT;
                          default -> HEARTBEAT;
                        });
                  }
                });
        var client = agent.client().build();
        var subscription = client.follow(POLL, events)) {
      assertEquals(503, events.next(AgentException.class).statusCode());
      events.synchronizedAt("Mill", 1);
      assertEquals(503, events.next(AgentException.class).statusCode());
      events.synchronizedAt("Mill", 1);
      assertTrue(events.next(Streams.class).observations().isEmpty());
      subscription.close();
      assertEquals("Mill", client.probe().devices().get(0).name());
    }
  }

  @Test
  void bufferedPagesDrainInSequenceOrderAndCountIsBoundedByBuffer() throws Exception {
    var requests = new LinkedBlockingQueue<String>();
    var events = new Recorder();
    try (var agent =
            new TestAgent(
                exchange -> {
                  var uri = exchange.getRequestURI();
                  String response =
                      switch (uri.getPath()) {
                        case "/gateway/probe" -> PROBE;
                        case "/gateway/current" -> CURRENT;
                        case "/gateway/sample" -> {
                          String query = uri.getQuery();
                          if (query == null) throw new IOException("Missing sample query");
                          requests.add(query);
                          yield query.startsWith("from=2")
                              ? page(4, 4, position(3) + position(2))
                              : page(5, 4, position(4));
                        }
                        default -> throw new IOException("Unexpected request: " + uri);
                      };
                  send(exchange, 200, response);
                });
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.synchronizedAt("Mill", 1);
      assertEquals(
          List.of("20", "30"),
          events.next(Streams.class).observations().stream().map(Observation::value).toList());
      assertEquals("40", events.next(Streams.class).observations().get(0).value());
      assertEquals("from=2&count=8", requests.remove());
      assertEquals("from=4&count=8", requests.remove());
    }
  }

  @Test
  void idleAgentRejectsNextSequenceAndRequiresValidatedOverlap() throws Exception {
    var samples = new AtomicInteger();
    var events = new Recorder();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String path = exchange.getRequestURI().getPath();
                  if (path.endsWith("/probe")) {
                    send(exchange, 200, PROBE);
                  } else if (path.endsWith("/current")) {
                    send(exchange, 200, CURRENT);
                  } else if (!exchange.getRequestURI().getQuery().startsWith("from=1&")) {
                    send(exchange, 404, RANGE);
                  } else {
                    send(
                        exchange,
                        200,
                        samples.getAndIncrement() == 0
                            ? CURRENT
                            : page(3, 2, position(1) + position(2)));
                  }
                });
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.synchronizedAt("Mill", 1);
      assertTrue(events.next(Streams.class).observations().isEmpty());
      var delta = events.next(Streams.class).observations();
      assertEquals(1, delta.size());
      assertEquals("20", delta.get(0).value());
    }
  }

  static Stream<String> invalidWindows() {
    return Stream.of(
        page(4, 3, position(3)),
        page(3, 2, position(2) + position(2)),
        page(4, 3, position(2)),
        page(2, 1, "").replace("firstSequence=\"1\"", "firstSequence=\"4\""),
        page(3, 2, position(2)).replace("instanceId=\"1\"", "instanceId=\"2\""),
        page(3, 1, position(2)),
        page(2, 4, ""));
  }

  @ParameterizedTest
  @MethodSource("invalidWindows")
  void gapDuplicateOverrunOrRestartTriggersNewModelAndSnapshot(String invalid) throws Exception {
    var generation = new AtomicInteger();
    var events = new Recorder();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String response =
                      switch (exchange.getRequestURI().getPath()) {
                        case "/gateway/probe" ->
                            generation.getAndIncrement() == 0
                                ? PROBE
                                : PROBE.replace("Mill", "Lathe");
                        case "/gateway/current" -> CURRENT;
                        default -> generation.get() == 1 ? invalid : HEARTBEAT;
                      };
                  if (generation.get() > 1) {
                    response = response.replace("instanceId=\"1\"", "instanceId=\"2\"");
                  }
                  send(exchange, 200, response);
                });
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.synchronizedAt("Mill", 1);
      events.next(ContinuityException.class);
      events.synchronizedAt("Lathe", 2);
      assertTrue(events.next(Streams.class).observations().isEmpty());
    }
  }

  @Test
  void closingFromTheModelCallbackSkipsTheSnapshot() throws Exception {
    var done = new CountDownLatch(1);
    var workers = Executors.newSingleThreadScheduledExecutor();
    var snapshots = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange ->
                    send(
                        exchange,
                        200,
                        exchange.getRequestURI().getPath().endsWith("/probe") ? PROBE : CURRENT));
        var client = agent.client().pollingService(new PollingService(workers, workers)).build();
        var subscription =
            client.follow(
                POLL,
                new AgentListener() {
                  @Override
                  public void onModel(Devices model) {
                    client.close();
                    done.countDown();
                  }

                  @Override
                  public void onCurrent(Streams current) {
                    snapshots.incrementAndGet();
                  }
                })) {
      assertTrue(done.await(3, TimeUnit.SECONDS));
      assertFalse(
          workers.submit(() -> Thread.currentThread().isInterrupted()).get(2, TimeUnit.SECONDS));
      assertEquals(0, snapshots.get());
    } finally {
      workers.shutdownNow();
    }
  }

  @Test
  void invalidSnapshotIsNeverPublished() throws Exception {
    var events = new Recorder();
    var currentCalls = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String path = exchange.getRequestURI().getPath();
                  if (path.endsWith("/probe")) {
                    send(exchange, 200, PROBE);
                  } else {
                    send(
                        exchange,
                        200,
                        switch (currentCalls.getAndIncrement()) {
                          case 0 -> page(2, 1, position(2));
                          case 1 -> page(2, 3, position(1));
                          default -> CURRENT;
                        });
                  }
                });
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.next(ContinuityException.class);
      events.next(ContinuityException.class);
      events.synchronizedAt("Mill", 1);
    }
  }

  @Test
  void omittedTimestampOnHeartbeatDoesNotHideModelChange() throws Exception {
    var events = new Recorder();
    var calls = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String path = exchange.getRequestURI().getPath();
                  String reply =
                      path.endsWith("/probe")
                          ? PROBE
                          : path.endsWith("/current") ? CURRENT : HEARTBEAT;
                  int request = calls.getAndIncrement();
                  if (request != 2) {
                    String change = request < 2 ? TIME : "2026-01-01T00:00:00Z";
                    reply =
                        reply.replace(
                            "<Header ", "<Header deviceModelChangeTime='" + change + "' ");
                  }
                  send(exchange, 200, reply);
                });
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.synchronizedAt("Mill", 1);
      assertTrue(events.next(Streams.class).observations().isEmpty());
      events.next(ContinuityException.class);
    }
  }

  @Test
  void modelLifecycleEventForcesReprobe() throws Exception {
    var events = new Recorder();
    var probes = new AtomicInteger();
    String event =
        streams(
            3,
            2,
            "<Events><DeviceChanged dataItemId='c' sequence='2' timestamp='"
                + TIME
                + "'>u</DeviceChanged></Events>");
    try (var agent =
            new TestAgent(
                exchange ->
                    send(
                        exchange,
                        200,
                        switch (exchange.getRequestURI().getPath()) {
                          case "/gateway/probe" ->
                              probes.getAndIncrement() == 0
                                  ? PROBE
                                  : PROBE.replace("Mill", "Robot");
                          case "/gateway/current" -> CURRENT;
                          default -> event;
                        }));
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.synchronizedAt("Mill", 1);
      assertEquals("Probe model changed", events.next(ContinuityException.class).getMessage());
      events.synchronizedAt("Robot", 1);
    }
  }

  @Test
  void detectsDeviceModelChangeTime() throws Exception {
    var events = new Recorder();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String response =
                      switch (exchange.getRequestURI().getPath()) {
                        case "/gateway/probe" -> PROBE;
                        case "/gateway/current" -> CURRENT;
                        default -> HEARTBEAT;
                      };
                  String change = response.equals(HEARTBEAT) ? "2026-01-01T00:00:00Z" : TIME;
                  send(
                      exchange,
                      200,
                      response.replace(
                          "<Header ", "<Header deviceModelChangeTime='" + change + "' "));
                });
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, events)) {
      events.synchronizedAt("Mill", 1);
      assertEquals("Device model changed", events.next(ContinuityException.class).getMessage());
    }
  }

  @Test
  void oldAgentWithoutChangeTimestampIsReprobed() throws Exception {
    var calls = new AtomicInteger();
    var events = new Recorder();
    try (var agent =
            new TestAgent(
                exchange ->
                    send(
                        exchange,
                        200,
                        switch (exchange.getRequestURI().getPath()) {
                          case "/gateway/probe" ->
                              calls.getAndIncrement() == 0 ? PROBE : PROBE.replace("Mill", "Robot");
                          case "/gateway/current" -> CURRENT;
                          default -> HEARTBEAT;
                        }));
        var client = agent.client().build();
        var ignoredSubscription = client.follow(POLL, Duration.ofMillis(1), events)) {
      events.synchronizedAt("Mill", 1);
      assertEquals("Probe model changed", events.next(ContinuityException.class).getMessage());
      events.synchronizedAt("Robot", 1);
    }
  }

  @Test
  void multipartDisconnectResynchronizesWithACompleteSnapshot() throws Exception {
    var events = new Recorder();
    var queries = new LinkedBlockingQueue<String>();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String path = exchange.getRequestURI().getPath();
                  if (path.endsWith("/probe")) {
                    send(exchange, 200, PROBE);
                  } else if (path.endsWith("/current")) {
                    send(exchange, 200, CURRENT);
                  } else {
                    queries.add(exchange.getRequestURI().getQuery());
                    multipart(
                        exchange,
                        part(HEARTBEAT)
                            + part(page(3, 2, position(2)))
                            + "--bnd\r\nContent-Length: 500\r\n\r\n<MT");
                  }
                });
        var client = agent.client().build();
        var ignoredSubscription =
            client.followStream(Duration.ZERO, Duration.ofSeconds(5), events)) {
      events.synchronizedAt("Mill", 1);
      assertTrue(events.next(Streams.class).observations().isEmpty());
      assertEquals("20", events.next(Streams.class).observations().get(0).value());
      events.next(EOFException.class);
      events.synchronizedAt("Mill", 1);
      assertTrue(events.next(Streams.class).observations().isEmpty());
      assertEquals("from=2&count=8&interval=0&heartbeat=5000", queries.remove());
      assertEquals("from=2&count=8&interval=0&heartbeat=5000", queries.remove());
    }
  }

  @Test
  void missingHeartbeatTriggersTimeoutAndResynchronization() throws Exception {
    var events = new Recorder();
    var attempts = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String path = exchange.getRequestURI().getPath();
                  if (path.endsWith("/probe")) {
                    send(exchange, 200, PROBE);
                  } else if (path.endsWith("/current")) {
                    send(exchange, 200, CURRENT);
                  } else if (attempts.getAndIncrement() == 0) {
                    multipart(exchange, part(HEARTBEAT));
                    try {
                      new java.util.concurrent.CountDownLatch(1).await();
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                  } else {
                    multipart(exchange, part(page(3, 2, position(2))));
                  }
                });
        var client = agent.client().timeout(Duration.ofSeconds(1)).build();
        var ignoredSubscription =
            client.followStream(Duration.ZERO, Duration.ofMillis(250), events)) {
      events.synchronizedAt("Mill", 1);
      assertTrue(events.next(Streams.class).observations().isEmpty());
      events.next(HttpTimeoutException.class);
      events.synchronizedAt("Mill", 1);
      assertEquals("20", events.next(Streams.class).observations().get(0).value());
    }
  }

  @Test
  void closeInterruptsBlockedMultipartReadAndKeepsClientAlive() throws Exception {
    var worker = new LinkedBlockingQueue<Thread>();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String path = exchange.getRequestURI().getPath();
                  if (path.endsWith("/probe")) {
                    TestAgent.send(exchange, 200, PROBE);
                  } else if (path.endsWith("/current")) {
                    TestAgent.send(exchange, 200, CURRENT);
                  } else {
                    TestAgent.multipart(exchange, part(HEARTBEAT));
                    try {
                      new java.util.concurrent.CountDownLatch(1).await();
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                  }
                });
        var client = agent.client().build();
        var subscription =
            client.followStream(
                Duration.ZERO,
                Duration.ofSeconds(5),
                new AgentListener() {
                  @Override
                  public void onSample(Streams sample) {
                    worker.add(Thread.currentThread());
                  }
                })) {
      Thread reader = worker.poll(3, TimeUnit.SECONDS);
      assertNotNull(reader);
      assertNull(worker.poll(200, TimeUnit.MILLISECONDS));
      subscription.close();
      reader.join(2000);
      assertFalse(reader.isAlive(), "Subscription still blocked in response body");
      assertEquals("Mill", client.probe().devices().get(0).name());
    }
  }

  @Test
  void verifyWindowHandlesUInt64BoundariesAroundLongMaxAndMaxUInt64() throws IOException {
    BigInteger longMax = BigInteger.valueOf(Long.MAX_VALUE);
    BigInteger longMaxMinus2 = longMax.subtract(BigInteger.TWO);
    BigInteger longMaxMinus1 = longMax.subtract(BigInteger.ONE);
    BigInteger twoTo63 = longMax.add(BigInteger.ONE);
    BigInteger maxUInt64 = new BigInteger("18446744073709551615");
    BigInteger maxMinus1 = maxUInt64.subtract(BigInteger.ONE);
    BigInteger maxMinus2 = maxUInt64.subtract(BigInteger.TWO);

    // Fast path right up to Long.MAX_VALUE.
    Streams upToLongMax =
        decodeStreams(
            longMaxMinus2, longMaxMinus1, longMax, obsXml(longMaxMinus2) + obsXml(longMaxMinus1));
    assertDoesNotThrow(() -> Follower.verifyWindow(longMaxMinus2, upToLongMax));

    // Crossing Long.MAX_VALUE -> 2^63 falls back to BigInteger cleanly.
    Streams crossing =
        decodeStreams(longMaxMinus1, longMax, twoTo63, obsXml(longMaxMinus1) + obsXml(longMax));
    assertDoesNotThrow(() -> Follower.verifyWindow(longMaxMinus1, crossing));

    // Near 2^64 - 1.
    Streams nearMax =
        decodeStreams(maxMinus2, maxMinus1, maxUInt64, obsXml(maxMinus2) + obsXml(maxMinus1));
    assertDoesNotThrow(() -> Follower.verifyWindow(maxMinus2, nearMax));

    // Heartbeat at Long.MAX_VALUE and at 2^64 - 1.
    Streams heartbeatLongMax = decodeStreams(longMaxMinus1, longMaxMinus1, longMax, "");
    assertDoesNotThrow(() -> Follower.verifyWindow(longMax, heartbeatLongMax));
    Streams heartbeatMax = decodeStreams(maxMinus1, maxMinus1, maxUInt64, "");
    assertDoesNotThrow(() -> Follower.verifyWindow(maxUInt64, heartbeatMax));

    // Exceeds buffer end at Long.MAX_VALUE fast path.
    Streams exceedsBuffer = decodeStreams(longMaxMinus2, longMaxMinus2, longMax, "");
    assertThrows(ContinuityException.class, () -> Follower.verifyWindow(longMax, exceedsBuffer));

    // Sequence mismatch crossing into 64-bit unsigned.
    Streams badSeq = decodeStreams(BigInteger.ONE, maxUInt64, BigInteger.TWO, obsXml(maxUInt64));
    assertThrows(ContinuityException.class, () -> Follower.verifyWindow(BigInteger.ONE, badSeq));

    // Gap near 2^64 - 1.
    Streams gapNearMax =
        decodeStreams(maxMinus2, maxMinus1, maxUInt64, obsXml(maxMinus2) + obsXml(maxUInt64));
    assertThrows(ContinuityException.class, () -> Follower.verifyWindow(maxMinus2, gapNearMax));
  }

  private static Streams decodeStreams(
      BigInteger first, BigInteger last, BigInteger next, String samples) throws IOException {
    String xml =
        """
        <MTConnectStreams>
          <Header instanceId="1" bufferSize="8" firstSequence="%s" lastSequence="%s" nextSequence="%s"/>
          <Streams><DeviceStream uuid="u"><ComponentStream componentId="d">
            <Samples>%s</Samples>
          </ComponentStream></DeviceStream></Streams>
        </MTConnectStreams>"""
            .formatted(first, last, next, samples);
    return (Streams) decode(xml);
  }

  private static String obsXml(BigInteger sequence) {
    return "<Position dataItemId=\"x\" sequence=\"%s\" timestamp=\"%s\">1</Position>"
        .formatted(sequence, TIME);
  }

  private static final class Recorder implements AgentListener {
    private final LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();

    @Override
    public void onModel(Devices model) {
      events.add(model);
    }

    @Override
    public void onCurrent(Streams current) {
      events.add(current);
    }

    @Override
    public void onSample(Streams sample) {
      events.add(sample);
    }

    @Override
    public void onFailure(IOException cause) {
      events.add(cause);
    }

    private <T> T next(Class<T> type) throws InterruptedException {
      return assertInstanceOf(type, events.poll(5, TimeUnit.SECONDS));
    }

    private void synchronizedAt(String name, int instance) throws InterruptedException {
      assertEquals(name, next(Devices.class).devices().get(0).name());
      var current = next(Streams.class);
      assertEquals(BigInteger.valueOf(instance), current.header().instanceId());
      assertEquals("10", current.observations().get(0).value());
    }
  }
}
