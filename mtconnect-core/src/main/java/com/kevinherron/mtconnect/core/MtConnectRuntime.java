package com.kevinherron.mtconnect.core;

import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.opcua.mtconnect.ConnectionState;
import com.kevinherron.opcua.mtconnect.MtConnectBinding;
import com.kevinherron.opcua.mtconnect.MtConnectBinding.AgentOptions;
import com.kevinherron.opcua.mtconnect.MtConnectBinding.MonitoredItems;
import java.net.http.HttpClient;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns one binding and the clients registered with it. The host owns the server. Registrations may
 * precede server startup and survive server replacement. All lifecycle changes are serialized, but
 * polling and recovery run independently for each agent.
 */
public final class MtConnectRuntime implements AutoCloseable {
  private static final Logger logger = LoggerFactory.getLogger(MtConnectRuntime.class);

  private final Map<String, Agent> agents = new ConcurrentHashMap<>();
  private OpcUaServer server;
  private MtConnectBinding binding;
  private volatile MtConnectBinding runningBinding;
  private MonitoredItems retained;
  private HttpClient httpClient;
  private ExecutorService httpExecutor;
  private boolean running;
  private volatile boolean closed;

  /**
   * Install the namespaces once per server. When the host supplies a replacement, retire the old
   * readers and retain any monitored items the host kept alive. Call start() when Milo is ready.
   */
  public synchronized void bind(OpcUaServer server) {
    checkOpen();
    Objects.requireNonNull(server);
    if (this.server == server) {
      return;
    }

    if (binding != null) {
      if (retained == null) {
        retained = binding.monitoredItems();
      }
      var previous = binding;
      binding = null;
      runningBinding = null;
      this.server = null;
      running = false;
      previous.close();
    }

    var next = new MtConnectBinding(server);
    next.startup();
    binding = next;
    this.server = server;
  }

  /** Opt in only if this runtime is the server's sole condition producer. */
  public synchronized void installConditionRefresh() {
    if (binding == null || running) {
      throw new IllegalStateException("Install condition refresh between bind and start");
    }
    binding.installConditionRefresh();
  }

  /**
   * Start polling after server startup. Repeated notifications for the same server are harmless.
   */
  public synchronized void start() {
    if (binding == null) {
      throw new IllegalStateException("No OPC UA server bound");
    }
    if (running) {
      return;
    }
    running = true;
    for (Agent agent : agents.values()) {
      try {
        agent.start();
      } catch (RuntimeException failure) {
        // Keep the remaining agents available even if one host initializer fails.
        logger.error("Unable to start MTConnect agent {}", agent.config.id(), failure);
      }
    }
    runningBinding = binding;
    if (retained != null) {
      binding.restoreMonitoredItems(retained);
      retained = null;
    }
  }

  /** Recheck zero-interval values after a host-side change that does not update the nodes. */
  public void resampleZeroIntervalItems() {
    MtConnectBinding current = runningBinding;
    if (current != null) {
      try {
        current.resampleZeroIntervalItems();
      } catch (IllegalStateException ignored) {
        // The binding closed or was replaced concurrently.
      }
    }
  }

  /** Register an agent without HTTP credentials or host-specific node and event filters. */
  public Agent register(AgentConfiguration config) {
    return register(config, Optional.empty(), AgentOptions.DEFAULT);
  }

  /**
   * Create a client immediately. Supply the complete Authorization header value for an HTTPS agent,
   * or an empty Optional. Close the handle to remove just this registration.
   */
  public synchronized Agent register(
      AgentConfiguration config, Optional<String> authorization, AgentOptions options) {
    checkOpen();
    Objects.requireNonNull(config);
    Objects.requireNonNull(authorization);
    Objects.requireNonNull(options);
    if (agents.containsKey(config.id())) {
      throw new IllegalArgumentException("Duplicate agent ID: " + config.id());
    }

    var agent = new Agent(config, config.createClient(authorization, sharedHttpClient()), options);
    try {
      if (running) {
        agent.start();
      }
      agents.put(config.id(), agent);
      return agent;
    } catch (RuntimeException | Error failure) {
      agent.closed = true;
      agent.client.close();
      throw failure;
    }
  }

  synchronized HttpClient httpClient() {
    return httpClient;
  }

  private HttpClient sharedHttpClient() {
    if (httpClient == null) {
      int maxThreads = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
      var nextThread = new AtomicInteger(1);
      var executor =
          new ThreadPoolExecutor(
              maxThreads,
              maxThreads,
              60L,
              TimeUnit.SECONDS,
              new LinkedBlockingQueue<>(),
              task -> {
                var thread = new Thread(task, "mtconnect-http-" + nextThread.getAndIncrement());
                thread.setDaemon(true);
                return thread;
              });
      executor.allowCoreThreadTimeOut(true);
      try {
        // Leave connectTimeout unset so each agent's per-request timeout governs connect and read.
        httpClient =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).executor(executor).build();
        httpExecutor = executor;
      } catch (RuntimeException | Error failure) {
        executor.shutdownNow();
        throw failure;
      }
    }
    return httpClient;
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("Runtime closed");
    }
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    running = false;
    runningBinding = null;
    agents.values().forEach(agent -> agent.closed = true);
    try {
      if (binding != null) {
        binding.close();
      }
    } finally {
      agents.values().forEach(agent -> agent.client.close());
      agents.clear();
      binding = null;
      server = null;
      retained = null;
      if (httpExecutor != null) {
        httpExecutor.shutdown();
        httpExecutor = null;
      }
      httpClient = null;
    }
  }

  /** A registration belongs to its creator, even when a later one reuses the same ID. */
  public final class Agent implements AutoCloseable {
    private final AgentConfiguration config;
    private final MtConnectClient client;
    private final AgentOptions options;
    private volatile boolean closed;

    private Agent(AgentConfiguration config, MtConnectClient client, AgentOptions options) {
      this.config = config;
      this.client = client;
      this.options = options;
    }

    private void start() {
      logger.info(
          "Following agent {} at {} (interval {})", config.id(), config.url(), config.interval());
      binding.addAgent(config.id(), client, config.interval(), options);
    }

    /** Current observation reader state. Asset refresh has separate diagnostics. */
    public ConnectionState state() {
      if (closed || MtConnectRuntime.this.closed || agents.get(config.id()) != this) {
        return ConnectionState.STOPPED;
      }
      MtConnectBinding current = runningBinding;
      if (current != null) {
        return current.connectionState(config.id());
      }
      return closed || MtConnectRuntime.this.closed || agents.get(config.id()) != this
          ? ConnectionState.STOPPED
          : ConnectionState.CONNECTING;
    }

    @Override
    public void close() {
      synchronized (MtConnectRuntime.this) {
        if (agents.remove(config.id(), this)) {
          closed = true;
          try {
            if (running) {
              binding.removeAgent(config.id());
            }
          } finally {
            client.close();
          }
        }
      }
    }
  }
}
