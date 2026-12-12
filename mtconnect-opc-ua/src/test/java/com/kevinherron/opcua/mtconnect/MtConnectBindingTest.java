package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.MtConnectClient;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MtConnectBindingTest {
  @TempDir Path directory;

  private OpcUaServer runningServer() throws Exception {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(
                    new FileBasedCertificateQuarantine(directory.toFile())))
            .setEndpoints(
                Set.of(
                    EndpointConfig.newBuilder().setBindAddress("127.0.0.1").setBindPort(0).build()))
            .build();

    var server =
        new OpcUaServer(
            config,
            profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
    server.getNamespaceTable().add("urn:test:unrelated");
    server.startup().get();
    return server;
  }

  @Test
  void attachesToARunningServerAndReleasesNodesAndCachedTypes() throws Exception {
    var server = runningServer();
    try {
      var manager = server.getAddressSpaceManager();
      var refresh =
          (UaMethodNode)
              manager.getManagedNode(NodeIds.ConditionType_ConditionRefresh).orElseThrow();
      var refresh2 =
          (UaMethodNode)
              manager.getManagedNode(NodeIds.ConditionType_ConditionRefresh2).orElseThrow();
      var previous = refresh.getInvocationHandler();
      var previous2 = refresh2.getInvocationHandler();
      var originalReferences = manager.getManagedReferences(NodeIds.ObjectsFolder);

      var table = server.getNamespaceTable();
      table.add(MtConnectNamespace.NAMESPACE_URI);
      var root = new NodeId(table.add(MtConnectBinding.NAMESPACE_URI), "devices");
      var device = MtConnectNodeIds.MTDeviceType.toNodeIdOrThrow(table);
      var sample = MtConnectNodeIds.MTSampleType.toNodeIdOrThrow(table);
      var link = MtConnectNodeIds.HasMTReference.toNodeIdOrThrow(table);
      var asset = MtConnectNodeIds.AssetEventDataType.toNodeIdOrThrow(table);

      assertFalse(server.getObjectTypeTree().containsType(device));
      assertFalse(server.getVariableTypeTree().containsType(sample));
      assertFalse(server.getReferenceTypeTree().containsType(link));
      assertFalse(server.getDataTypeTree().containsType(asset));

      try (var binding = new MtConnectBinding(server)) {
        binding.startup();
        try (var duplicate = new MtConnectBinding(server)) {
          assertThrows(IllegalStateException.class, duplicate::startup);
        }
        assertSame(previous, refresh.getInvocationHandler());
        assertSame(previous2, refresh2.getInvocationHandler());
        assertTrue(manager.getManagedNode(root).isPresent());
        assertTrue(server.getObjectTypeTree().containsType(device));
        assertTrue(server.getVariableTypeTree().containsType(sample));
        assertTrue(server.getReferenceTypeTree().containsType(link));
        assertTrue(server.getDataTypeTree().containsType(asset));
      }

      assertTrue(manager.getManagedNode(device).isEmpty());
      assertTrue(manager.getManagedNode(root).isEmpty());
      assertEquals(originalReferences, manager.getManagedReferences(NodeIds.ObjectsFolder));
      assertFalse(server.getObjectTypeTree().containsType(device));
      assertFalse(server.getVariableTypeTree().containsType(sample));
      assertFalse(server.getReferenceTypeTree().containsType(link));
      assertFalse(server.getDataTypeTree().containsType(asset));

      try (var replacement = new MtConnectBinding(server)) {
        replacement.startup();
        assertTrue(manager.getManagedNode(root).isPresent());
        replacement.installConditionRefresh();
        assertNotSame(previous, refresh.getInvocationHandler());
        assertNotSame(previous2, refresh2.getInvocationHandler());
        assertThrows(IllegalStateException.class, replacement::installConditionRefresh);
      }
      assertSame(previous, refresh.getInvocationHandler());
      assertSame(previous2, refresh2.getInvocationHandler());
      assertTrue(server.getEventFactory().isRunning());
    } finally {
      server.shutdown().get();
    }
  }

  @Test
  void loadsTheModelOnAHostThread() throws Exception {
    var server = runningServer();
    var thread = Thread.currentThread();
    var original = thread.getContextClassLoader();
    try (var binding = new MtConnectBinding(server)) {
      thread.setContextClassLoader(ClassLoader.getPlatformClassLoader());
      binding.startup();
      assertSame(ClassLoader.getPlatformClassLoader(), thread.getContextClassLoader());
    } finally {
      thread.setContextClassLoader(original);
      server.shutdown().get();
    }
  }

  @Test
  void resamplesOnlyLiveZeroIntervalItemsWhenHostAccessChanges() throws Exception {
    var server = runningServer();
    try (var binding = new MtConnectBinding(server)) {
      assertThrows(IllegalStateException.class, binding::resampleZeroIntervalItems);
      binding.startup();
      var ns = server.getNamespaceTable().getIndex(MtConnectBinding.NAMESPACE_URI);
      var id = new NodeId(ns, "agent/offline/property/Connected");
      var samples = new LinkedBlockingQueue<DataValue>();
      var changes = item(server, id, 0, samples);
      var periodic = item(server, id, 1000, samples);
      var manager = server.getAddressSpaceManager();
      manager.onDataItemsCreated(List.of(changes, periodic));
      samples.clear();
      binding.resampleZeroIntervalItems();
      assertEquals(StatusCodes.Bad_NodeIdUnknown, samples.remove().statusCode().value());
      assertTrue(samples.isEmpty());
      manager.onDataItemsDeleted(List.of(changes));
      binding.resampleZeroIntervalItems();
      assertTrue(samples.isEmpty());
      manager.onDataItemsDeleted(List.of(periodic));
      binding.close();
      assertThrows(IllegalStateException.class, binding::resampleZeroIntervalItems);
    } finally {
      server.shutdown().get();
    }
  }

  @Test
  void fastCloseCleansUpServerReferencesWhileRemoveAgentIsScoped() throws Exception {
    var server = runningServer();
    var http = startAgentServer();
    var additionalParent = new NodeId(1, "Devices/Custom");
    var options = new MtConnectBinding.AgentOptions(Optional.of(additionalParent), node -> {});
    try (var eastClient =
            MtConnectClient.builder(
                    URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/"))
                .build();
        var westClient =
            MtConnectClient.builder(
                    URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/"))
                .build()) {
      var manager = server.getAddressSpaceManager();
      var originalObjectsRefs = manager.getManagedReferences(NodeIds.ObjectsFolder);
      var originalServerRefs = manager.getManagedReferences(NodeIds.Server);

      NodeId eastDevice;
      NodeId westDevice;
      try (var binding = new MtConnectBinding(server)) {
        binding.startup();
        var ns = server.getNamespaceTable().getIndex(MtConnectBinding.NAMESPACE_URI);
        assertNotNull(ns, MtConnectBinding.NAMESPACE_URI);
        eastDevice = new NodeId(ns, "agent/east/device/machine");
        westDevice = new NodeId(ns, "agent/west/device/machine");

        binding.addAgent("east", eastClient, Duration.ofMillis(25), options);
        binding.addAgent("west", westClient, Duration.ofMillis(25), options);

        eventually(
            () -> {
              assertEquals(ConnectionState.CONNECTED, binding.connectionState("east"));
              assertEquals(ConnectionState.CONNECTED, binding.connectionState("west"));
              assertTrue(manager.getManagedNode(eastDevice).isPresent());
              assertTrue(manager.getManagedNode(westDevice).isPresent());
            });

        var eastAsset = new NodeId(ns, "agent/east/asset/bar-1");
        var westAsset = new NodeId(ns, "agent/west/asset/bar-1");
        eventually(
            () -> {
              assertTrue(manager.getManagedNode(eastAsset).isPresent());
              assertTrue(manager.getManagedNode(westAsset).isPresent());
            });
        assertFalse(hasDedicatedWorkers());
        assertTrue(
            manager.getManagedReferences(NodeIds.Server).stream()
                .anyMatch(ref -> ref.getTargetNodeId().equals(eastDevice.expanded())));
        assertTrue(
            manager.getManagedReferences(NodeIds.Server).stream()
                .anyMatch(ref -> ref.getTargetNodeId().equals(westDevice.expanded())));

        // Removing east leaves west's inventory intact.
        binding.removeAgent("east");
        assertEquals(ConnectionState.STOPPED, binding.connectionState("east"));
        assertEquals(ConnectionState.CONNECTED, binding.connectionState("west"));
        assertTrue(manager.getManagedNode(eastDevice).isEmpty());
        assertTrue(manager.getManagedNode(westDevice).isPresent());
        assertTrue(
            manager.getManagedReferences(NodeIds.Server).stream()
                .noneMatch(ref -> ref.getTargetNodeId().equals(eastDevice.expanded())));
        assertTrue(
            manager.getManagedReferences(NodeIds.Server).stream()
                .anyMatch(ref -> ref.getTargetNodeId().equals(westDevice.expanded())));
        assertEquals(1, manager.getManagedReferences(additionalParent).size());
        assertTrue(manager.getManagedNode(eastAsset).isEmpty());
        assertTrue(manager.getManagedNode(westAsset).isPresent());
        assertFalse(hasDedicatedWorkers());

        // Closing the binding unregisters InstanceSpace cleanly and stops remaining subscriptions.
        binding.close();
        assertEquals(ConnectionState.STOPPED, binding.connectionState("west"));
        assertTrue(manager.getManagedNode(westDevice).isEmpty());
        assertEquals(originalObjectsRefs, manager.getManagedReferences(NodeIds.ObjectsFolder));
        assertEquals(originalServerRefs, manager.getManagedReferences(NodeIds.Server));
        assertTrue(manager.getManagedReferences(additionalParent).isEmpty());
        assertTrue(manager.getManagedNode(westAsset).isEmpty());
        eventually(() -> assertFalse(hasDedicatedWorkers()));
      }
    } finally {
      http.stop(0);
      server.shutdown().get();
    }
  }

  private static HttpServer startAgentServer() throws IOException {
    var probe =
        """
        <MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.5">
          <Header instanceId="1" assetBufferSize="10"/>
          <Devices><Device id="d" uuid="machine" name="Machine"><DataItems>
            <DataItem id="x" type="POSITION" category="SAMPLE" units="MILLIMETER"/>
          </DataItems></Device></Devices>
        </MTConnectDevices>
        """
            .getBytes(StandardCharsets.UTF_8);
    var current =
        """
        <MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.5">
          <Header instanceId="1" firstSequence="1" lastSequence="1" nextSequence="2"/>
          <Streams><DeviceStream uuid="machine"><ComponentStream componentId="d"><Samples>
            <Position dataItemId="x" sequence="1" timestamp="2026-01-01T00:00:00Z">12.5</Position>
          </Samples></ComponentStream></DeviceStream></Streams>
        </MTConnectStreams>
        """
            .getBytes(StandardCharsets.UTF_8);
    var sample =
        """
        <MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.5">
          <Header instanceId="1" firstSequence="1" lastSequence="1" nextSequence="2"/>
          <Streams/>
        </MTConnectStreams>
        """
            .getBytes(StandardCharsets.UTF_8);
    var assets =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.5">
          <Header instanceId="1" assetCount="1"/>
          <Assets><RawMaterial assetId="bar-1" timestamp="2026-01-01T00:00:00Z"><Form>BAR</Form></RawMaterial></Assets>
        </MTConnectAssets>
        """
            .getBytes(StandardCharsets.UTF_8);

    var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext(
        "/",
        exchange -> {
          try (exchange) {
            byte[] body =
                switch (exchange.getRequestURI().getPath()) {
                  case "/probe" -> probe;
                  case "/current" -> current;
                  case "/sample" -> sample;
                  case "/assets" -> assets;
                  default -> null;
                };
            if (body == null) {
              exchange.sendResponseHeaders(404, -1);
              return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/xml");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    http.start();
    return http;
  }

  private static boolean hasDedicatedWorkers() {
    return Thread.getAllStackTraces().keySet().stream()
        .anyMatch(
            thread ->
                thread.isAlive()
                    && (thread.getName().startsWith("mtconnect-assets-")
                        || thread.getName().equals("mtconnect-follow")));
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

  @Test
  void restoresSurvivingItemsAfterTheOldServerHasStopped() throws Exception {
    var original = runningServer();
    var samples = new LinkedBlockingQueue<DataValue>();
    MtConnectBinding.MonitoredItems snapshot;
    try (var binding = new MtConnectBinding(original)) {
      binding.startup();
      var table = original.getNamespaceTable();
      var ns = table.getIndex(MtConnectBinding.NAMESPACE_URI);
      assertNotNull(ns, MtConnectBinding.NAMESPACE_URI);
      var connected = new NodeId(ns, "agent/cell/property/Connected");
      var enumeration = MtConnectNodeIds.AvailabilityDataType_EnumStrings.toNodeIdOrThrow(table);
      var byException = item(original, connected, 0, samples);
      var periodic = item(original, connected, 1000, samples);
      var deleted = item(original, connected, 2000, samples);
      var model = item(original, enumeration, 1000, samples);
      var event =
          new MonitoredEventItem(
              original,
              null,
              uint(2),
              uint(1),
              new ReadValueId(
                  new NodeId(ns, "agent/cell/device/lathe"),
                  AttributeId.EventNotifier.uid(),
                  null,
                  null),
              MonitoringMode.Reporting,
              TimestampsToReturn.Both,
              uint(2),
              0,
              uint(1),
              true);

      var manager = original.getAddressSpaceManager();
      manager.onDataItemsCreated(List.of(byException, periodic, deleted, model));
      manager.onEventItemsCreated(List.of(event));
      manager.onDataItemsDeleted(List.of(deleted));
      original.shutdown().get();
      snapshot = binding.monitoredItems();
      assertEquals(List.of(model), snapshot.modelItems());
      assertEquals(Set.of(byException, periodic), Set.copyOf(snapshot.instanceItems()));
      assertEquals(List.of(event), snapshot.eventItems());
    } finally {
      original.shutdown().get();
    }

    var replacement = runningServer();
    try (var client = MtConnectClient.builder(URI.create("http://127.0.0.1:1/")).build();
        var binding = new MtConnectBinding(replacement)) {
      binding.startup();
      samples.clear();
      binding.restoreMonitoredItems(snapshot);
      assertEquals(StatusCodes.Bad_NodeIdUnknown, samples.remove().statusCode().value());
      binding.addAgent("cell", client);
      assertEquals(false, samples.remove().value().value());

      var manager = replacement.getAddressSpaceManager();
      manager.onDataItemsDeleted(snapshot.modelItems());
      manager.onDataItemsDeleted(snapshot.instanceItems());
      manager.onEventItemsDeleted(snapshot.eventItems());
      assertEquals(
          new MtConnectBinding.MonitoredItems(List.of(), List.of(), List.of()),
          binding.monitoredItems());
    } finally {
      replacement.shutdown().get();
    }
  }

  static DataItem item(
      OpcUaServer server, NodeId id, double interval, LinkedBlockingQueue<DataValue> samples) {
    // Periodic items are retained even when disabled. These test items have no session.
    return new MonitoredDataItem(
        server,
        null,
        uint(1),
        uint(1),
        new ReadValueId(id, AttributeId.Value.uid(), null, null),
        interval == 0 ? MonitoringMode.Reporting : MonitoringMode.Disabled,
        TimestampsToReturn.Both,
        uint(1),
        interval,
        uint(1),
        true) {
      @Override
      public void setValue(DataValue value) {
        samples.add(value);
      }
    };
  }
}
