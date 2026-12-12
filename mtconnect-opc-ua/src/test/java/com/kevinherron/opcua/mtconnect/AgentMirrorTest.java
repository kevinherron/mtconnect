package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.MtConnectXml;
import com.kevinherron.mtconnect.PollingService;
import com.kevinherron.mtconnect.Streams;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentMirrorTest {
  private static final String PROBE =
      """
      <MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.5">
        <Header instanceId="1" assetBufferSize="0"/>
        <Devices><Device id="d" name="Mill" uuid="d">
          <DataItems>
            <DataItem id="temp" category="SAMPLE" type="TEMPERATURE" units="CELSIUS"/>
          </DataItems>
        </Device></Devices>
      </MTConnectDevices>
      """;
  private static final String PROBE_WITH_ASSETS =
      """
      <MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.5">
        <Header instanceId="1" assetBufferSize="10"/>
        <Devices><Device id="d" name="Mill" uuid="d">
          <DataItems>
            <DataItem id="temp" category="SAMPLE" type="TEMPERATURE" units="CELSIUS"/>
            <DataItem id="asset" category="EVENT" type="ASSET_CHANGED"/>
          </DataItems>
        </Device></Devices>
      </MTConnectDevices>
      """;

  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
  private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
  private CompanionModel model;
  private NodeId root;

  @BeforeAll
  void start(@TempDir Path dir) {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(new FileBasedCertificateQuarantine(dir.toFile())))
            .build();
    server = new OpcUaServer(config, profile -> null);
    namespace = MtConnectNamespace.create(server);
    namespace.startup();
    space = new InstanceSpace(server, timer);
    space.startup();
    model = new CompanionModel(space, namespace);
    server.getEventFactory().startup();
    var nodes = new Nodes(space, model);
    root =
        nodes.folder(NodeIds.ObjectsFolder, "devices", nodes.local("MTConnectDevices")).getNodeId();
    nodes.install(null);
  }

  @AfterAll
  void close() {
    space.shutdown();
    timer.shutdownNow();
    namespace.shutdown();
    server.shutdown().join();
  }

  private static Devices devices(String xml) throws IOException {
    return (Devices)
        MtConnectXml.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private static Streams streams(long nextSequence, String body) throws IOException {
    String xml =
        """
        <MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.5">
          <Header instanceId="1" nextSequence="%d" creationTime="2025-01-01T00:00:05Z"/>
          <Streams><DeviceStream uuid="d"><ComponentStream componentId="d">
            %s
          </ComponentStream></DeviceStream></Streams>
        </MTConnectStreams>
        """
            .formatted(nextSequence, body);
    return (Streams)
        MtConnectXml.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private UaVariableNode variable(String path) {
    var node = space.getNodeManager().get(new NodeId(space.getNamespaceIndex(), path));
    assertNotNull(node, path);
    return assertInstanceOf(UaVariableNode.class, node);
  }

  private static AtomicInteger countValueWrites(UaVariableNode variable) {
    var count = new AtomicInteger();
    variable.addAttributeObserver(
        (node, attribute, value) -> {
          if (attribute == AttributeId.Value) {
            count.incrementAndGet();
          }
        });
    return count;
  }

  @Test
  void repeatedFailuresDoNotRewriteDisconnectedStatusOrGraph() throws IOException {
    try (var client = MtConnectClient.builder(URI.create("http://127.0.0.1:1/")).build();
        var mirror =
            new AgentMirror(
                space, model, root, "cell", client, MtConnectBinding.AgentOptions.DEFAULT)) {
      mirror.onModel(devices(PROBE));
      mirror.onCurrent(
          streams(
              10,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:01Z" dataItemId="temp" sequence="9">21</Temperature></Samples>
              """));
      assertEquals(ConnectionState.CONNECTED, mirror.state());

      var connected = variable("agent/cell/property/Connected");
      var nextSequence = variable("agent/cell/property/NextSequence");
      var assetCount = variable("agent/cell/property/AssetCount");
      var temp = variable("agent/cell/device/d/item/temp");

      var connectedWrites = countValueWrites(connected);
      var nextSequenceWrites = countValueWrites(nextSequence);
      var assetCountWrites = countValueWrites(assetCount);
      var tempWrites = countValueWrites(temp);

      mirror.onFailure(new IOException("first"));
      assertEquals(ConnectionState.DISCONNECTED, mirror.state());
      assertEquals(false, connected.getValue().value().value());
      assertEquals(StatusCodes.Bad_NoCommunication, nextSequence.getValue().statusCode().value());
      assertEquals(StatusCodes.Bad_NoCommunication, assetCount.getValue().statusCode().value());
      assertEquals(StatusCodes.Bad_NoCommunication, temp.getValue().statusCode().value());
      assertEquals(1, connectedWrites.get());
      assertEquals(1, nextSequenceWrites.get());
      assertEquals(1, assetCountWrites.get());
      assertEquals(1, tempWrites.get());

      // Repeated disconnect retries must not rewrite status or device graph nodes.
      mirror.onFailure(new IOException("second"));
      mirror.onFailure(new IOException("third"));
      assertEquals(ConnectionState.DISCONNECTED, mirror.state());
      assertEquals(1, connectedWrites.get());
      assertEquals(1, nextSequenceWrites.get());
      assertEquals(1, assetCountWrites.get());
      assertEquals(1, tempWrites.get());

      // Reconnecting restores good status, and a later disconnect notifies once again.
      mirror.onCurrent(
          streams(
              10,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:02Z" dataItemId="temp" sequence="9">22</Temperature></Samples>
              """));
      assertEquals(ConnectionState.CONNECTED, mirror.state());
      assertEquals(true, connected.getValue().value().value());
      assertTrue(nextSequence.getValue().statusCode().isGood());
      assertEquals(ulong(10), nextSequence.getValue().value().value());

      int beforeSecondDisconnect = tempWrites.get();
      mirror.onFailure(new IOException("fourth"));
      mirror.onFailure(new IOException("fifth"));
      assertEquals(beforeSecondDisconnect + 1, tempWrites.get());
      assertEquals(StatusCodes.Bad_NoCommunication, temp.getValue().statusCode().value());

      // If /probe updates the model while disconnected and /current then fails, mark it offline.
      mirror.onModel(devices(PROBE.replace("name=\"Mill\"", "name=\"Mill2\"")));
      var replacedTemp = variable("agent/cell/device/d/item/temp");
      assertEquals(
          StatusCodes.Bad_WaitingForInitialData, replacedTemp.getValue().statusCode().value());
      var replacedWrites = countValueWrites(replacedTemp);
      mirror.onFailure(new IOException("current failed"));
      mirror.onFailure(new IOException("still down"));
      assertEquals(1, replacedWrites.get());
      assertEquals(StatusCodes.Bad_NoCommunication, replacedTemp.getValue().statusCode().value());
    }
  }

  @Test
  void agentStatusSkipsUnchangedNextSequenceAndAssetCountWritesAndRecoversAfterBadStatus()
      throws IOException {
    var group = new Nodes(space, model);
    try {
      var folder = group.folder(root, "agent/status-test", group.local("status-test"));
      var status = new AgentStatus(group, folder);
      group.install(null);

      var nextSequence = variable("agent/status-test/property/NextSequence");
      var lastContact = variable("agent/status-test/property/LastContact");
      var assetCount = variable("agent/status-test/property/AssetCount");

      var nextWrites = countValueWrites(nextSequence);
      var contactWrites = countValueWrites(lastContact);
      var assetWrites = countValueWrites(assetCount);

      status.received(streams(10, ""));
      assertEquals(1, nextWrites.get());
      assertEquals(1, contactWrites.get());
      assertEquals(ulong(10), nextSequence.getValue().value().value());

      // Unchanged nextSequence skips the write while LastContact still updates.
      status.received(streams(10, ""));
      assertEquals(1, nextWrites.get());
      assertEquals(2, contactWrites.get());

      status.received(streams(11, ""));
      assertEquals(2, nextWrites.get());
      assertEquals(ulong(11), nextSequence.getValue().value().value());

      // After disconnect, receiving the same nextSequence must still restore Good quality.
      status.disconnected();
      assertEquals(3, nextWrites.get());
      assertEquals(StatusCodes.Bad_NoCommunication, nextSequence.getValue().statusCode().value());
      assertEquals(1, assetWrites.get());
      assertEquals(StatusCodes.Bad_NoCommunication, assetCount.getValue().statusCode().value());

      status.received(streams(11, ""));
      assertEquals(4, nextWrites.get());
      assertTrue(nextSequence.getValue().statusCode().isGood());
      assertEquals(ulong(11), nextSequence.getValue().value().value());

      // AssetCount skips duplicate counts while good, but rewrites after pending/unavailable.
      status.inventoryUpdated(3);
      assertEquals(2, assetWrites.get());
      assertEquals(uint(3), assetCount.getValue().value().value());

      status.inventoryUpdated(3);
      assertEquals(2, assetWrites.get());

      status.inventoryUpdated(5);
      assertEquals(3, assetWrites.get());
      assertEquals(uint(5), assetCount.getValue().value().value());

      status.inventoryPending();
      assertEquals(4, assetWrites.get());
      assertEquals(
          StatusCodes.Bad_WaitingForInitialData, assetCount.getValue().statusCode().value());

      status.inventoryUpdated(5);
      assertEquals(5, assetWrites.get());
      assertTrue(assetCount.getValue().statusCode().isGood());
      assertEquals(uint(5), assetCount.getValue().value().value());

      status.inventoryUnavailable();
      assertEquals(6, assetWrites.get());
      assertEquals(StatusCodes.Bad_NoCommunication, assetCount.getValue().statusCode().value());

      status.inventoryUpdated(5);
      assertEquals(7, assetWrites.get());
      assertTrue(assetCount.getValue().statusCode().isGood());
      assertEquals(uint(5), assetCount.getValue().value().value());
    } finally {
      group.remove();
    }
  }

  @Test
  void inventoryTasksFollowAgentLifecycleAndShareThePool() throws Exception {
    var http = startAssetServer(new AtomicReference<>(assetsDocument("")));
    var url = URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
    var options = MtConnectBinding.AgentOptions.DEFAULT;
    try (var client = MtConnectClient.builder(url).build();
        var first = new AgentMirror(space, model, root, "first", client, options);
        var second = new AgentMirror(space, model, root, "second", client, options)) {
      var snapshot = streams(1, "");
      var enabled = devices(PROBE_WITH_ASSETS);
      var disabled = devices(PROBE);
      var queue = timer.getQueue();

      first.onModel(disabled);
      first.onCurrent(snapshot);
      assertTrue(queue.isEmpty());

      first.onModel(enabled);
      first.onCurrent(snapshot);
      second.onModel(enabled);
      second.onCurrent(snapshot);
      eventually(
          () -> {
            assertEquals(
                uint(0), variable("agent/first/property/AssetCount").getValue().value().value());
            assertEquals(
                uint(0), variable("agent/second/property/AssetCount").getValue().value().value());
            assertEquals(2, queue.size());
          });

      first.close();
      assertEquals(1, queue.size());
      second.onFailure(new IOException("disconnected"));
      assertTrue(queue.isEmpty());

      second.onModel(enabled);
      second.onCurrent(snapshot);
      eventually(
          () -> {
            assertEquals(
                uint(0), variable("agent/second/property/AssetCount").getValue().value().value());
            assertEquals(1, queue.size());
          });
      second.onModel(disabled);
      second.onCurrent(snapshot);
      assertTrue(queue.isEmpty());
    } finally {
      http.stop(0);
    }
  }

  @Test
  void periodicInventoryDoesNotWaitForTheMirrorLock() throws Exception {
    var requests = new AtomicInteger();
    var http = startAssetServer(new AtomicReference<>(assetsDocument("")), requests);
    var url = URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
    try (var client = MtConnectClient.builder(url).build();
        var mirror =
            new AgentMirror(
                space, model, root, "timer", client, MtConnectBinding.AgentOptions.DEFAULT)) {
      mirror.onModel(devices(PROBE_WITH_ASSETS));
      mirror.onCurrent(streams(1, ""));
      eventually(() -> assertEquals(1, requests.get()));

      // Run the scheduled trigger now, while another thread holds the mirror during an update.
      synchronized (mirror) {
        Runnable trigger = timer.getQueue().element();
        assertTrue(timer.remove(trigger));
        timer.execute(trigger);
        timer.submit(() -> {}).get(2, TimeUnit.SECONDS);
      }
      eventually(() -> assertEquals(2, requests.get()));
    } finally {
      http.stop(0);
    }
  }

  @Test
  void invalidatingQueuedAndActiveInventoryLetsRecoveryProceedWithoutWaitingForOldBodies()
      throws Exception {
    var entered = new CountDownLatch(8);
    var release = new CountDownLatch(1);
    var queries = new LinkedBlockingQueue<String>();
    var handlers = Executors.newCachedThreadPool();
    var workers = Executors.newFixedThreadPool(2);
    var deadlines = new ScheduledThreadPoolExecutor(1);
    var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.setExecutor(handlers);
    http.createContext(
        "/assets",
        exchange -> {
          try (exchange) {
            String query = exchange.getRequestURI().getQuery();
            queries.add(query);
            byte[] bytes = assetsDocument("").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            if (entered.getCount() != 0) {
              exchange.getResponseBody().flush();
              entered.countDown();
              try {
                release.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
              }
            }
            exchange.getResponseBody().write(bytes);
          }
        });
    http.start();
    var url = URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
    var options = MtConnectBinding.AgentOptions.DEFAULT;
    try (var client =
            MtConnectClient.builder(url)
                .pollingService(new PollingService(workers, deadlines))
                .build();
        var active = new AgentMirror(space, model, root, "active", client, options);
        var queued = new AgentMirror(space, model, root, "queued", client, options)) {
      for (int i = 0; i < 7; i++) client.assetsAsync(1, (assets, error) -> {});
      var snapshot = streams(1, "");
      active.onModel(devices(PROBE_WITH_ASSETS));
      active.onCurrent(snapshot);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      queries.clear();

      // All inventory slots are occupied. Disable assets while this request is still queued.
      queued.onModel(devices(PROBE_WITH_ASSETS.replace("10", "20")));
      queued.onCurrent(snapshot);
      queued.onModel(devices(PROBE));
      queued.onCurrent(snapshot);

      active.onFailure(new IOException("disconnected"));
      active.onModel(devices(PROBE_WITH_ASSETS));
      active.onCurrent(snapshot);
      assertEquals("count=10", queries.poll(3, TimeUnit.SECONDS));
      eventually(
          () ->
              assertTrue(
                  variable("agent/active/property/AssetCount").getValue().statusCode().isGood()));
      assertTrue(queries.isEmpty());
    } finally {
      release.countDown();
      http.stop(0);
      handlers.shutdownNow();
      workers.shutdownNow();
      deadlines.shutdownNow();
    }
  }

  @Test
  void onSampleIsNotBlockedWhileAssetPrepareRunsConcurrently() throws Exception {
    String toolXml =
        assetsDocument(
            """
            <CuttingTool assetId="01" timestamp="2025-01-01T00:00:01Z" deviceUuid="d">
              <CuttingToolLifeCycle>
                <ToolLife type="MINUTES">86</ToolLife>
              </CuttingToolLifeCycle>
            </CuttingTool>
            """);
    var payload = new AtomicReference<>(toolXml);
    var requests = new AtomicInteger();
    var http = startAssetServer(payload, requests);
    var prepareEntered = new CountDownLatch(1);
    var releasePrepare = new CountDownLatch(1);
    var options =
        new MtConnectBinding.AgentOptions(
            Optional.empty(),
            node -> {
              if ("agent/concurrent/asset/01".equals(node.getNodeId().getIdentifier())) {
                prepareEntered.countDown();
                try {
                  assertTrue(releasePrepare.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }
            });

    try (var client =
            MtConnectClient.builder(
                    URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/"))
                .build();
        var mirror = new AgentMirror(space, model, root, "concurrent", client, options)) {
      mirror.onModel(devices(PROBE_WITH_ASSETS));
      mirror.onCurrent(
          streams(
              10,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:01Z" dataItemId="temp" sequence="9">21</Temperature></Samples>
              """));

      assertTrue(prepareEntered.await(5, TimeUnit.SECONDS), "Asset prepare did not start");

      // While assets.prepare is paused off-lock, onSample must proceed without blocking.
      mirror.onSample(
          streams(
              11,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:02Z" dataItemId="temp" sequence="10">42.5</Temperature></Samples>
              """));
      assertEquals(
          42.5, variable("agent/concurrent/device/d/item/temp").getValue().value().value());
      assertFalse(
          space
              .getNodeManager()
              .containsNode(new NodeId(space.getNamespaceIndex(), "agent/concurrent/asset/01")));

      // Only one additional fetch should run after the current inventory commits.
      payload.set(toolXml.replace(">86<", ">91<"));
      for (int i = 11; i < 21; i++) {
        mirror.onSample(
            streams(
                i + 1,
                """
                <Events><AssetChanged timestamp="2025-01-01T00:00:02Z" dataItemId="asset" sequence="%d">01</AssetChanged></Events>
                """
                    .formatted(i)));
      }
      assertEquals(1, requests.get());
      releasePrepare.countDown();

      eventually(
          () -> {
            assertEquals(
                uint(1),
                variable("agent/concurrent/property/AssetCount").getValue().value().value());
            assertEquals(
                91d,
                variable("agent/concurrent/asset/01/LifeCycle/ToolLife/MINUTES")
                    .getValue()
                    .value()
                    .value());
            assertEquals(2, requests.get());
          });
    } finally {
      releasePrepare.countDown();
      http.stop(0);
    }
  }

  @Test
  void stalePrepareIsDiscardedOnDisconnectAndModelChangeWithoutMutatingLiveState()
      throws Exception {
    var payload =
        new AtomicReference<>(
            assetsDocument(
                """
                <CuttingTool assetId="tool-1" timestamp="2025-01-01T00:00:01Z" deviceUuid="d">
                  <CuttingToolLifeCycle>
                    <ToolLife type="MINUTES">86</ToolLife>
                  </CuttingToolLifeCycle>
                </CuttingTool>
                """));
    var http = startAssetServer(payload);
    var workers = new ForkJoinPool(2);
    var pauseTarget = new AtomicReference<String>();
    var prepareEntered = new AtomicReference<CountDownLatch>();
    var releasePrepare = new AtomicReference<CountDownLatch>();
    var options =
        new MtConnectBinding.AgentOptions(
            Optional.empty(),
            node -> {
              String target = pauseTarget.get();
              if (target != null && target.equals(node.getNodeId().getIdentifier())) {
                pauseTarget.set(null);
                prepareEntered.get().countDown();
                try {
                  assertTrue(releasePrepare.get().await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }
            });

    try (var client =
            MtConnectClient.builder(
                    URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/"))
                .pollingService(new PollingService(workers, timer))
                .build();
        var mirror = new AgentMirror(space, model, root, "stale", client, options)) {
      mirror.onModel(devices(PROBE_WITH_ASSETS));
      mirror.onCurrent(
          streams(
              10,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:01Z" dataItemId="temp" sequence="9">21</Temperature></Samples>
              """));

      eventually(
          () ->
              assertEquals(
                  86d,
                  variable("agent/stale/asset/tool-1/LifeCycle/ToolLife/MINUTES")
                      .getValue()
                      .value()
                      .value()));

      var minutes = variable("agent/stale/asset/tool-1/LifeCycle/ToolLife/MINUTES");
      var observed = new CopyOnWriteArrayList<DataValue>();
      minutes.addAttributeObserver(
          (node, attr, value) -> {
            if (attr == AttributeId.Value && value instanceof DataValue dv) {
              observed.add(dv);
            }
          });

      // Part A: Disconnect while an inventory prepare is mid-flight.
      // tool-1 sorts before tool-2, so tool-1 is already staged when tool-2 pauses prepare.
      payload.set(
          assetsDocument(
              """
              <CuttingTool assetId="tool-1" timestamp="2025-01-01T00:00:02Z" deviceUuid="d">
                <CuttingToolLifeCycle>
                  <ToolLife type="MINUTES">72</ToolLife>
                </CuttingToolLifeCycle>
              </CuttingTool>
              <RawMaterial assetId="tool-2" timestamp="2025-01-01T00:00:02Z"><Form>BAR</Form></RawMaterial>
              """));
      var enteredA = new CountDownLatch(1);
      var releaseA = new CountDownLatch(1);
      prepareEntered.set(enteredA);
      releasePrepare.set(releaseA);
      pauseTarget.set("agent/stale/asset/tool-2");

      mirror.onSample(
          streams(
              11,
              """
              <Events><AssetChanged timestamp="2025-01-01T00:00:02Z" dataItemId="asset" sequence="10">tool-2</AssetChanged></Events>
              """));
      assertTrue(enteredA.await(5, TimeUnit.SECONDS), "Part A prepare did not start");

      // Staged changes for tool-1 must not have mutated the live retained variable.
      assertEquals(86d, minutes.getValue().value().value());

      mirror.onFailure(new IOException("disconnected"));
      assertEquals(StatusCodes.Bad_NoCommunication, minutes.getValue().statusCode().value());

      // A fresh inventory must be able to commit while the stale prepare is still paused.
      payload.set(
          assetsDocument(
              """
              <CuttingTool assetId="tool-1" timestamp="2025-01-01T00:00:03Z" deviceUuid="d">
                <CuttingToolLifeCycle>
                  <ToolLife type="MINUTES">39</ToolLife>
                </CuttingToolLifeCycle>
              </CuttingTool>
              """));
      mirror.onCurrent(
          streams(
              12,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:03Z" dataItemId="temp" sequence="11">22</Temperature></Samples>
              """));
      eventually(
          () -> {
            assertTrue(minutes.getValue().statusCode().isGood());
            assertEquals(39d, minutes.getValue().value().value());
          });
      releaseA.countDown();
      assertTrue(workers.awaitQuiescence(5, TimeUnit.SECONDS));

      assertEquals(39d, minutes.getValue().value().value());
      assertFalse(
          space
              .getNodeManager()
              .containsNode(new NodeId(space.getNamespaceIndex(), "agent/stale/asset/tool-2")));
      assertTrue(
          observed.stream().noneMatch(dv -> Double.valueOf(72d).equals(dv.value().value())),
          "Stale prepare value 72 leaked to live node: " + observed);

      // Part B: Model change (calling assets.clear()) while prepare is mid-flight.
      // tool-0 sorts before tool-1, so resuming after clear() exercises staging against cleared
      // previous Nodes.
      payload.set(
          assetsDocument(
              """
              <RawMaterial assetId="tool-0" timestamp="2025-01-01T00:00:04Z"><Form>ROLL</Form></RawMaterial>
              <CuttingTool assetId="tool-1" timestamp="2025-01-01T00:00:04Z" deviceUuid="d">
                <CuttingToolLifeCycle>
                  <ToolLife type="MINUTES">55</ToolLife>
                </CuttingToolLifeCycle>
              </CuttingTool>
              """));
      var enteredB = new CountDownLatch(1);
      var releaseB = new CountDownLatch(1);
      prepareEntered.set(enteredB);
      releasePrepare.set(releaseB);
      pauseTarget.set("agent/stale/asset/tool-0");

      mirror.onSample(
          streams(
              13,
              """
              <Events><AssetChanged timestamp="2025-01-01T00:00:04Z" dataItemId="asset" sequence="12">tool-0</AssetChanged></Events>
              """));
      assertTrue(enteredB.await(5, TimeUnit.SECONDS), "Part B prepare did not start");

      mirror.onModel(devices(PROBE_WITH_ASSETS.replace("name=\"Mill\"", "name=\"Mill2\"")));
      assertEquals(
          StatusCodes.Bad_WaitingForInitialData,
          variable("agent/stale/property/AssetCount").getValue().statusCode().value());

      releaseB.countDown();
      assertTrue(workers.awaitQuiescence(5, TimeUnit.SECONDS));

      payload.set(
          assetsDocument(
              """
              <RawMaterial assetId="tool-4" timestamp="2025-01-01T00:00:05Z"><Form>SHEET</Form></RawMaterial>
              """));
      mirror.onCurrent(
          streams(
              14,
              """
              <Samples><Temperature timestamp="2025-01-01T00:00:05Z" dataItemId="temp" sequence="13">23</Temperature></Samples>
              """));
      eventually(
          () -> {
            assertEquals(
                uint(1), variable("agent/stale/property/AssetCount").getValue().value().value());
            assertEquals(
                "SHEET", variable("agent/stale/asset/tool-4/Form").getValue().value().value());
          });

      assertFalse(
          space
              .getNodeManager()
              .containsNode(new NodeId(space.getNamespaceIndex(), "agent/stale/asset/tool-0")));
      assertFalse(
          space
              .getNodeManager()
              .containsNode(new NodeId(space.getNamespaceIndex(), "agent/stale/asset/tool-1")));
    } finally {
      CountDownLatch latch = releasePrepare.get();
      if (latch != null) {
        latch.countDown();
      }
      workers.shutdownNow();
      http.stop(0);
    }
  }

  private static String assetsDocument(String body) {
    return """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7">
          <Header instanceId="1"/><Assets>%s</Assets>
        </MTConnectAssets>
        """
        .formatted(body);
  }

  private static HttpServer startAssetServer(AtomicReference<String> xml) throws IOException {
    return startAssetServer(xml, new AtomicInteger());
  }

  private static HttpServer startAssetServer(AtomicReference<String> xml, AtomicInteger requests)
      throws IOException {
    var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext(
        "/assets",
        exchange -> {
          requests.incrementAndGet();
          byte[] body = xml.get().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/xml");
          exchange.sendResponseHeaders(200, body.length);
          try (var out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    http.start();
    return http;
  }

  private static void eventually(Runnable check) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    AssertionError last = null;
    while (System.nanoTime() < deadline) {
      try {
        check.run();
        return;
      } catch (AssertionError e) {
        last = e;
        Thread.sleep(20);
      }
    }
    throw last != null ? last : new AssertionError("Timed out waiting for condition");
  }
}
