package com.kevinherron.mtconnect.core;

import static com.kevinherron.opcua.mtconnect.ConnectionState.CONNECTED;
import static com.kevinherron.opcua.mtconnect.ConnectionState.CONNECTING;
import static com.kevinherron.opcua.mtconnect.ConnectionState.DISCONNECTED;
import static com.kevinherron.opcua.mtconnect.ConnectionState.STOPPED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.opcua.mtconnect.ConnectionState;
import com.kevinherron.opcua.mtconnect.MtConnectBinding;
import com.kevinherron.opcua.mtconnect.MtConnectBinding.AgentOptions;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MtConnectRuntimeTest {
  @TempDir Path directory;
  private OpcUaServer server;
  private final MtConnectRuntime runtime = new MtConnectRuntime();

  @BeforeEach
  void setup() {
    server = newServer();
  }

  private OpcUaServer newServer() {
    var endpoint = EndpointConfig.newBuilder().setBindAddress("127.0.0.1").setBindPort(0).build();
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(
                    new FileBasedCertificateQuarantine(directory.toFile())))
            .setEndpoints(Set.of(endpoint))
            .build();
    return new OpcUaServer(
        config,
        profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
  }

  @AfterEach
  void shutdown() {
    try {
      runtime.close();
    } finally {
      server.shutdown().join();
    }
  }

  @Test
  void hostRefreshMayRaceBindingAndShutdown() throws Exception {
    runtime.resampleZeroIntervalItems();
    runtime.bind(server);
    runtime.resampleZeroIntervalItems();
    server.startup().get();
    runtime.start();
    runtime.resampleZeroIntervalItems();
    runtime.close();
    runtime.resampleZeroIntervalItems();
    assertTrue(server.getAddressSpaceManager().getManagedNode(NodeIds.Server).isPresent());
  }

  @Test
  void registrationsSurviveServerReplacementAndRepeatedNotifications() throws Exception {
    try (var upstream = new Simulator(18)) {
      var agent = runtime.register(upstream.config("Mill A"));
      assertThrows(IllegalStateException.class, runtime::start);
      assertThrows(IllegalStateException.class, runtime::installConditionRefresh);

      try (var owner = new MtConnectRuntime()) {
        owner.bind(server);
        assertThrows(IllegalStateException.class, () -> runtime.bind(server));
        assertThrows(IllegalStateException.class, runtime::start);
      }

      runtime.bind(server);
      runtime.installConditionRefresh();
      assertEquals(CONNECTING, agent.state());
      assertTrue(server.getAddressSpaceManager().getManagedNode(id("agent/Mill%20A")).isEmpty());

      server.startup().join();
      runtime.start();
      await(agent, CONNECTED);
      var original = position("Mill%20A");
      assertEquals(18.0, original.getValue().value().value());
      runtime.bind(server);
      runtime.start();
      assertSame(original, position("Mill%20A"));
      assertThrows(IllegalStateException.class, runtime::installConditionRefresh);

      var previous = server;
      previous.shutdown().join();
      upstream.position = 27;
      server = newServer();
      server.startup().join();
      runtime.bind(server);
      assertEquals(CONNECTING, agent.state());
      assertTrue(previous.getAddressSpaceManager().getManagedNode(original.getNodeId()).isEmpty());
      runtime.start();
      await(agent, CONNECTED);
      var restored = position("Mill%20A");
      assertNotSame(original, restored);
      assertEquals(original.getNodeId(), restored.getNodeId());
      assertEquals(27.0, restored.getValue().value().value());

      runtime.close();
      assertEquals(STOPPED, agent.state());
      assertTrue(server.getAddressSpaceManager().getManagedNode(restored.getNodeId()).isEmpty());
      assertTrue(server.getAddressSpaceManager().getManagedNode(NodeIds.Server).isPresent());
      assertThrows(IllegalStateException.class, () -> runtime.register(upstream.config("mill")));
      assertThrows(IllegalStateException.class, () -> runtime.bind(server));
    }
  }

  @Test
  void outageRecoveryAndReconfigurationAreLocalToOneAgent() throws Exception {
    server.startup().join();
    runtime.bind(server);
    runtime.start();

    try (var left = new Simulator(10);
        var right = new Simulator(20)) {
      var mill = runtime.register(left.config("mill"));
      var lathe = runtime.register(right.config("lathe"));
      await(mill, CONNECTED);
      await(lathe, CONNECTED);
      var leftNode = position("mill");
      var rightNode = position("lathe");
      assertEquals(10.0, leftNode.getValue().value().value());
      assertThrows(IllegalArgumentException.class, () -> runtime.register(right.config("mill")));

      left.position = null;
      await(mill, DISCONNECTED);
      assertEquals(CONNECTED, lathe.state());
      assertEquals(20.0, rightNode.getValue().value().value());
      left.position = 11;
      await(mill, CONNECTED);
      assertEquals(11.0, position("mill").getValue().value().value());

      mill.close();
      assertEquals(STOPPED, mill.state());
      assertTrue(server.getAddressSpaceManager().getManagedNode(leftNode.getNodeId()).isEmpty());
      var replacement = runtime.register(right.config("mill"));
      mill.close();
      await(replacement, CONNECTED);
      assertEquals(STOPPED, mill.state());
      assertEquals(leftNode.getNodeId(), position("mill").getNodeId());
      assertEquals(20.0, position("mill").getValue().value().value());
      assertSame(rightNode, position("lathe"));
    }
  }

  @Test
  void failedHostInitializerDoesNotBlockOtherAgentsOrReserveAnIdAfterRemoval() throws Exception {
    var failing =
        new AgentOptions(
            Optional.empty(),
            node -> {
              throw new IllegalStateException("failed");
            });

    try (var upstream = new Simulator(1)) {
      var config = upstream.config("broken");
      var broken = runtime.register(config, Optional.empty(), failing);
      var healthy = runtime.register(upstream.config("healthy"));
      server.startup().join();
      runtime.bind(server);
      runtime.start();
      await(healthy, CONNECTED);
      assertEquals(STOPPED, broken.state());
      assertTrue(server.getAddressSpaceManager().getManagedNode(id("agent/broken")).isEmpty());

      broken.close();
      assertThrows(
          IllegalStateException.class, () -> runtime.register(config, Optional.empty(), failing));
      await(runtime.register(config), CONNECTED);
      assertEquals(CONNECTED, healthy.state());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closingAnAgentOrTheRuntimeCancelsPendingRequests(boolean closeRuntime) throws Exception {
    server.startup().join();
    runtime.bind(server);
    runtime.start();

    try (var socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress("127.0.0.1", 0));
      socket.setSoTimeout(5000);
      var url = URI.create("http://127.0.0.1:" + socket.getLocalPort());
      var config = new AgentConfiguration("mill", url);

      var agent = runtime.register(config);
      try (var peer = socket.accept()) {
        peer.setSoTimeout(5000);
        var request = new BufferedReader(new InputStreamReader(peer.getInputStream(), UTF_8));
        assertEquals("GET /probe HTTP/1.1", request.readLine());
        // Consume the headers, then leave the request awaiting a response.
        String header;
        do {
          header = request.readLine();
          assertNotNull(header, "Connection closed before the end of the request headers");
        } while (!header.isEmpty());

        if (closeRuntime) {
          runtime.close();
        } else {
          agent.close();
        }

        assertEquals(-1, request.read(), "expected cancellation before the 15 s request timeout");
        assertEquals(STOPPED, agent.state());
      }
    }
  }

  @Test
  void clientEnforcesTheConfiguredDocumentLimit() throws Exception {
    server.startup().join();
    runtime.bind(server);
    runtime.start();

    try (var upstream = new Simulator(1)) {
      var config = upstream.config("mill");
      var limited =
          new AgentConfiguration(
              config.id(), config.url(), config.interval(), config.timeout(), 32);
      try (var agent = runtime.register(limited)) {
        await(agent, DISCONNECTED);
      }
      await(runtime.register(config), CONNECTED);
    }
  }

  @Test
  void rejectedInitialPollRetriesOnTheBorrowedPool() throws Exception {
    var worker = Executors.newSingleThreadExecutor();
    var timer = new ScheduledThreadPoolExecutor(1);
    var reject = new AtomicBoolean(true);
    Executor host =
        task -> {
          if (reject.getAndSet(false)) throw new RejectedExecutionException("busy");
          worker.execute(task);
        };
    try (var borrowed = new MtConnectRuntime(host, timer);
        var upstream = new Simulator(17)) {
      server.startup().join();
      borrowed.bind(server);
      var agent = borrowed.register(upstream.config("mill"));
      borrowed.start();
      await(agent, CONNECTED);
      assertFalse(reject.get());
      assertEquals(17.0, position("mill").getValue().value().value());
    } finally {
      worker.shutdownNow();
      timer.shutdownNow();
    }
  }

  @Test
  void borrowedPoolsRemainUsableAcrossReplacementAndShutdown() throws Exception {
    var worker = Executors.newSingleThreadExecutor();
    var timer = new ScheduledThreadPoolExecutor(1);
    timer.setRemoveOnCancelPolicy(true);
    try {
      var hostThread = worker.submit(Thread::currentThread).get(5, SECONDS);
      var installed = new LinkedBlockingQueue<Thread>();
      var options =
          new AgentOptions(
              Optional.empty(),
              node -> {
                if ("agent/mill/device/machine".equals(node.getNodeId().getIdentifier())) {
                  installed.add(Thread.currentThread());
                }
              });
      try (var borrowed = new MtConnectRuntime(worker, timer);
          var upstream = new Simulator(8)) {
        var registration = borrowed.register(upstream.config("mill"), Optional.empty(), options);
        for (int i = 0; i < 2; i++) {
          if (i > 0) {
            server.shutdown().join();
            server = newServer();
          }
          server.startup().join();
          borrowed.bind(server);
          borrowed.start();
          await(registration, CONNECTED);
          assertSame(hostThread, installed.poll(5, SECONDS));
          assertEquals(8.0, position("mill").getValue().value().value());
        }
      }
      assertSame(hostThread, worker.submit(Thread::currentThread).get(5, SECONDS));
      assertTrue(timer.schedule(() -> true, 0, SECONDS).get(5, SECONDS));
    } finally {
      worker.shutdownNow();
      timer.shutdownNow();
    }
  }

  @Test
  void multipleAgentsLazilyShareOneHttpClient() throws Exception {
    assertNull(runtime.httpClient());
    server.startup().join();
    runtime.bind(server);
    runtime.start();
    assertNull(runtime.httpClient());

    Set<Thread> before = selectorManagerThreads();
    try (var upstream = new Simulator(42)) {
      var agents = new ArrayList<MtConnectRuntime.Agent>();
      for (int i = 0; i < 10; i++) {
        agents.add(runtime.register(upstream.config("agent-" + i)));
      }
      var shared = runtime.httpClient();
      assertNotNull(shared);

      for (var agent : agents) {
        await(agent, CONNECTED);
      }

      Set<Thread> after = selectorManagerThreads();
      long added = after.stream().filter(thread -> !before.contains(thread)).count();
      assertTrue(
          added <= 1,
          "Expected at most one shared SelectorManager thread, saw " + added + " added");
      assertSame(shared, runtime.httpClient());
    }
  }

  @Test
  void stateAndResamplingDoNotBlockDuringLifecycleMutations() throws Exception {
    server.startup().join();
    runtime.bind(server);
    runtime.start();

    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var blockingOptions =
        new AgentOptions(
            Optional.empty(),
            node -> {
              if ("agent/slow".equals(node.getNodeId().getIdentifier())) {
                entered.countDown();
                try {
                  assertTrue(release.await(5, SECONDS));
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }
            });

    var executor = Executors.newSingleThreadExecutor();
    try (var upstream = new Simulator(7)) {
      var healthy = runtime.register(upstream.config("healthy"));
      await(healthy, CONNECTED);

      Future<MtConnectRuntime.Agent> registering =
          executor.submit(
              () -> runtime.register(upstream.config("slow"), Optional.empty(), blockingOptions));
      assertTrue(entered.await(5, SECONDS), "Expected slow registration to hold runtime lock");

      // Both state() and resampleZeroIntervalItems() must complete without waiting on register().
      assertEquals(CONNECTED, healthy.state());
      assertDoesNotThrow(runtime::resampleZeroIntervalItems);

      release.countDown();
      var slow = registering.get(5, SECONDS);
      await(slow, CONNECTED);
      assertEquals(CONNECTED, healthy.state());
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closingOneAgentCancelsItsRequestWithoutDisruptingSiblingAgents(boolean receivedHeaders)
      throws Exception {
    server.startup().join();
    runtime.bind(server);
    runtime.start();

    try (var upstream = new Simulator(15);
        var socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress("127.0.0.1", 0));
      socket.setSoTimeout(5000);

      var healthy = runtime.register(upstream.config("healthy"));
      await(healthy, CONNECTED);
      assertEquals(15.0, position("healthy").getValue().value().value());

      var hungUrl = URI.create("http://127.0.0.1:" + socket.getLocalPort());
      var hung = runtime.register(new AgentConfiguration("hung", hungUrl));
      try (var peer = socket.accept()) {
        peer.setSoTimeout(5000);
        var request = new BufferedReader(new InputStreamReader(peer.getInputStream(), UTF_8));
        assertEquals("GET /probe HTTP/1.1", request.readLine());
        String header;
        do {
          header = request.readLine();
          assertNotNull(header, "Connection closed before the end of the request headers");
        } while (!header.isEmpty());

        if (receivedHeaders) {
          peer.getOutputStream()
              .write("HTTP/1.1 200 OK\r\nContent-Length: 1024\r\n\r\n<".getBytes(UTF_8));
          peer.getOutputStream().flush();
        }
        hung.close();
        assertEquals(-1, request.read(), "Expected cancellation before the 15 s request timeout");
        assertEquals(STOPPED, hung.state());
      }

      // Sibling agent continues using the shared HttpClient without disruption.
      assertEquals(CONNECTED, healthy.state());
      upstream.position = null;
      await(healthy, DISCONNECTED);
      upstream.position = 33;
      await(healthy, CONNECTED);
      assertEquals(33.0, position("healthy").getValue().value().value());
    }
  }

  private static Set<Thread> selectorManagerThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getName().contains("SelectorManager"))
        .collect(Collectors.toSet());
  }

  private NodeId id(String path) {
    var index = server.getNamespaceTable().getIndex(MtConnectBinding.NAMESPACE_URI);
    assertNotNull(index, MtConnectBinding.NAMESPACE_URI);
    return new NodeId(index, path);
  }

  private UaVariableNode position(String agent) {
    var nodeId = id("agent/" + agent + "/device/machine/item/x");
    return (UaVariableNode) server.getAddressSpaceManager().getManagedNode(nodeId).orElseThrow();
  }

  private static void await(MtConnectRuntime.Agent agent, ConnectionState state) throws Exception {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (agent.state() != state && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(state, agent.state());
  }

  /** An idle sample feed. Each new synchronization reads the current position. */
  private static final class Simulator implements AutoCloseable {
    private static final String PROBE =
        """
        <MTConnectDevices>
          <Header instanceId="1" assetBufferSize="0"/>
          <Devices><Device id="d" uuid="machine" name="Machine"><DataItems>
            <DataItem id="x" type="POSITION" category="SAMPLE" units="MILLIMETER"/>
          </DataItems></Device></Devices>
        </MTConnectDevices>
        """;

    private final HttpServer http;
    private volatile Integer position;

    Simulator(int position) throws IOException {
      this.position = position;
      http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      http.createContext("/agent/", this::respond);
      http.start();
    }

    AgentConfiguration config(String id) {
      var url = URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/agent");
      return new AgentConfiguration(id, url, Duration.ofMillis(20), Duration.ofSeconds(5), 4096);
    }

    private void respond(HttpExchange exchange) throws IOException {
      try (exchange) {
        Integer value = position;
        if (value == null) {
          exchange.sendResponseHeaders(503, -1);
          return;
        }

        String body =
            switch (exchange.getRequestURI().getPath()) {
              case "/agent/probe" -> PROBE;
              case "/agent/current" ->
                  streams(
                      """
                  <DeviceStream uuid="machine"><ComponentStream componentId="d"><Samples>
                    <Position dataItemId="x" sequence="1" timestamp="2026-01-01T00:00:00Z">%d</Position>
                  </Samples></ComponentStream></DeviceStream>
                  """
                          .formatted(value));
              case "/agent/sample" -> streams("");
              default -> throw new IOException("Unexpected request " + exchange.getRequestURI());
            };
        byte[] bytes = body.getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    }

    private static String streams(String observations) {
      return """
          <MTConnectStreams>
            <Header instanceId="1" firstSequence="1" lastSequence="1" nextSequence="2"/>
            <Streams>%s</Streams>
          </MTConnectStreams>
          """
          .formatted(observations);
    }

    @Override
    public void close() {
      http.stop(0);
    }
  }
}
