package com.kevinherron.mtconnect.server;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.kevinherron.mtconnect.server.ControlledAgent.Snapshot;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * All observations of the server use an independent TCP session. The numeric expected identifiers
 * come directly from the published NodeSet so a generator change cannot mask a mapping regression.
 */
class ServerIT {
  private final LinkedBlockingQueue<DataValue> changes = new LinkedBlockingQueue<>();
  private ServerEvents events;
  private OpcUaClient client;
  private int companion;
  private int instances;

  private static int availablePort() throws Exception {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private void connect(int port) throws Exception {
    client = OpcUaClient.create("opc.tcp://127.0.0.1:" + port + "/mtconnect");
    client.connect();
    companion = namespaceIndex("http://opcfoundation.org/UA/MTConnect/v2/");
    instances = namespaceIndex("urn:mtconnect:instances");
  }

  private int namespaceIndex(String uri) {
    var index = client.getNamespaceTable().getIndex(uri);
    assertNotNull(index, uri);
    return index.intValue();
  }

  @Test
  @Timeout(60)
  void monitorsTheSameToolThroughPartialInventoryRestartAndReaddition(@TempDir Path directory)
      throws Exception {
    int port = availablePort();
    try (var agent = new ControlledAgent()) {
      Files.writeString(
          directory.resolve("server.conf"),
          """
          bind-port = %d
          agents = [{id = mill, url = "%s", interval = 60ms}]
          """
              .formatted(port, agent.url()));
      agent.publish(new Snapshot(1, 1, "1", false, false, true));
      try (var ignoredServer = MtConnectServer.start(directory, System::getenv)) {
        connect(port);
        try {
          var folder = new NodeId(instances, "agent/mill");
          var tool = new NodeId(instances, "agent/mill/asset/tool-1");
          eventually(() -> assertEquals("tool-1", read(child(tool, "AssetId"))));
          var life = child(child(tool, "LifeCycle"), "ToolLife[MINUTES]");
          assertEquals(
              new NodeId(instances, "agent/mill/asset/tool-1/LifeCycle/ToolLife/MINUTES"), life);
          assertEquals(
              new NodeId(instances, "type/MTToolLifeType").expanded(),
              browse(life, NodeIds.HasTypeDefinition).get(0).getNodeId());
          var write = client.writeValues(List.of(life), List.of(new DataValue(new Variant(999.0))));
          assertTrue(write.get(0).isBad());
          var subscription = subscribe(life);
          try {
            assertEquals(86d, nextSample().value().value());
            var next = new Snapshot(1, 2, "2", false, false, true);
            agent.publish(next);
            var update = nextSample();
            assertEquals(72d, update.value().value());
            assertEquals(new DateTime(next.time()), update.sourceTime());

            agent.partialInventory = true;
            agent.publish(new Snapshot(1, 3, "3", false, false, true));
            awaitQuality(StatusCodes.Bad_NoCommunication);
            assertEquals(true, read(child(folder, "Connected")));
            assertEquals("tool-1", read(child(tool, "AssetId")));
            assertEquals(
                StatusCodes.Bad_NoCommunication,
                client
                    .readValue(0, TimestampsToReturn.Both, child(tool, "Xml"))
                    .statusCode()
                    .value());
            agent.partialInventory = false;
            agent.publish(new Snapshot(1, 4, "4", false, false, true));
            awaitChange(v -> Double.valueOf(44d).equals(v.value().value()), "inventory recovery");

            agent.disconnect();
            awaitQuality(StatusCodes.Bad_NoCommunication);
            agent.publish(new Snapshot(2, 1, "5", false, false, true));
            awaitChange(v -> Double.valueOf(86d).equals(v.value().value()), "restart");
            agent.publish(new Snapshot(2, 2, "6", false, false, false));
            awaitQuality(StatusCodes.Bad_NodeIdUnknown);
            eventually(() -> assertTrue(children(child(folder, "Assets")).isEmpty()));
            agent.publish(new Snapshot(2, 3, "7", false, false, true));
            awaitChange(v -> Double.valueOf(58d).equals(v.value().value()), "re-added tool");
            assertEquals(life, child(child(tool, "LifeCycle"), "ToolLife[MINUTES]"));
          } finally {
            subscription.delete();
          }
        } finally {
          client.disconnect();
        }
      }
    }
  }

  @Test
  @Timeout(45)
  void samplingAtZeroReportsEveryTimeSeriesPoint(@TempDir Path directory) throws Exception {
    int port = availablePort();
    try (var agent = new ControlledAgent()) {
      Files.writeString(
          directory.resolve("server.conf"),
          """
          bind-port = %d
          agents = [{id = mill, url = "%s", interval = 60ms}]
          """
              .formatted(port, agent.url()));

      agent.publish(new Snapshot(1, 1, "1", false, true, false));
      try (var ignoredServer = MtConnectServer.start(directory, System::getenv)) {
        connect(port);
        try {
          NodeId temperature = new NodeId(instances, "agent/mill/device/machine/item/temp");
          eventually(() -> assertEquals(27.0, read(temperature)));
          var subscription = new OpcUaSubscription(client, 100.0);
          subscription.create();
          try {
            var item = OpcUaMonitoredItem.newDataItem(temperature);
            item.setSamplingInterval(0.0);
            item.setQueueSize(uint(10));
            item.setDataValueListener((ignored, value) -> changes.add(value));
            subscription.addMonitoredItems(List.of(item));
            subscription.synchronizeMonitoredItems();

            assertTrue(item.getCreateResult().orElseThrow().isGood());
            assertEquals(0.0, item.getRevisedSamplingInterval().orElseThrow());
            assertTrue(item.getRevisedQueueSize().orElseThrow().intValue() >= 3);
            assertEquals(27.0, nextSample().value().value());

            // A single MTConnect observation holds all three points. Its timestamp marks the last.
            var next = new Snapshot(1, 2, "2", false, true, false);
            agent.publish(next);
            for (int index = 0; index < 3; index++) {
              var sample = nextSample();
              assertEquals(26.0 + index, sample.value().value());
              assertEquals(new DateTime(next.time().minusMillis(2 - index)), sample.sourceTime());
            }

            agent.disconnect();
            awaitQuality(StatusCodes.Bad_NoCommunication);

            // The restarted agent has dropped the item. Recovery must use the same NodeId
            // and the original subscription when a subsequent model change restores it.
            agent.publish(new Snapshot(2, 1, "3", false, false, false));
            awaitQuality(StatusCodes.Bad_NodeIdUnknown);
            agent.publish(new Snapshot(2, 2, "4", false, true, false));
            awaitChange(
                v -> v.statusCode().isGood() && Double.valueOf(28.0).equals(v.value().value()),
                "temperature after model restoration");
          } finally {
            subscription.delete();
          }
        } finally {
          client.disconnect();
        }
      }
    }
  }

  private DataValue nextSample() throws InterruptedException {
    var sample = changes.poll(5, SECONDS);
    assertNotNull(sample, "Missing time series point");
    assertTrue(sample.statusCode().isGood(), sample.toString());
    return sample;
  }

  @Test
  @Timeout(60)
  void followsTwoAgentsThroughFailureRestartAndModelChange(@TempDir Path directory)
      throws Exception {
    int port = availablePort();

    try (var east = new ControlledAgent();
        var west = new ControlledAgent()) {
      Files.writeString(
          directory.resolve("server.conf"),
          """
          bind-port = %d
          agents = [
            {id = east, url = "%s", interval = 60ms},
            {id = west, url = "%s", interval = 60ms}
          ]
          """
              .formatted(port, east.url(), west.url()));

      // Duplicate device UUID, component and item IDs must be isolated by configured agent id.
      west.publish(new Snapshot(1, 1, "99", false, false, false));
      try (var ignoredServer = MtConnectServer.start(directory, System::getenv)) {
        connect(port);
        try {
          assertLink(NodeIds.Server_Namespaces, NodeIds.HasComponent, 3630);
          NodeId metadata = new NodeId(companion, 3630);
          assertEquals("2.00.01", read(child(metadata, "NamespaceVersion")));

          NodeId root = child(NodeIds.ObjectsFolder, "MTConnectDevices");
          NodeId folder = child(root, "east");
          NodeId connected = child(folder, "Connected");
          assertEquals(false, read(connected));
          NodeId other = new NodeId(instances, "agent/west/device/machine/item/xpos");
          eventually(() -> assertEquals(99.0, read(other)));

          var initial = new Snapshot(1, 1, "12.5", false, false, true);
          east.publish(initial);
          eventually(() -> assertEquals(true, read(connected)));
          assertEquals("2.0", read(child(folder, "SchemaVersion")));
          assertEquals("1", read(child(folder, "InstanceId")).toString());
          assertTrue(((Number) read(child(folder, "NextSequence"))).longValue() > 1);
          assertNotNull(read(child(folder, "LastContact")));
          eventually(() -> assertEquals("1", read(child(folder, "AssetCount")).toString()));
          NodeId device = child(folder, "Mill");
          NodeId position = checkModel(device, initial);
          NodeId assets = child(folder, "Assets");
          eventually(
              () ->
                  assertTrue(
                      read(child(child(assets, "CuttingTool[tool-1]"), "Xml"))
                          .toString()
                          .contains("T1")));

          var subscription = subscribe(position);
          try {
            awaitPosition(12.5);
            checkFaultAndRecovery(east, device, assets);
            east.disconnect();
            awaitQuality(StatusCodes.Bad_NoCommunication);
            assertEquals(false, read(connected));
            assertEquals(99.0, read(other));

            east.publish(new Snapshot(2, 1, "41", false, false, true));
            awaitPosition(41);
            eventually(() -> assertEquals("2", read(child(folder, "InstanceId")).toString()));
            // Model change without an instance restart, followed by an instance restart without a
            // disconnect.
            east.publish(new Snapshot(2, 2, "42", false, true, true));
            awaitPosition(42);
            assertEquals(28.0, read(child(device, "TemperatureTimeSeries")));
            east.publish(new Snapshot(3, 1, "43", false, false, true));
            awaitPosition(43);
            assertTrue(
                children(device).stream()
                    .noneMatch(r -> "TemperatureTimeSeries".equals(r.getBrowseName().getName())));
            assertEquals(99.0, read(other));
          } finally {
            subscription.delete();
          }
        } finally {
          client.disconnect();
        }
      }
    }
  }

  @Test
  @Timeout(30)
  void configuresServerLimitsBoundedExecutorAndSkipsUnchangedDerRewrite(@TempDir Path directory)
      throws Exception {
    int port = availablePort();
    Files.writeString(
        directory.resolve("server.conf"),
        """
        bind-port = %d
        agents = [{id = offline, url = "http://127.0.0.1:1/"}]
        """
            .formatted(port));

    Path der = directory.resolve("security/server.der");
    byte[] originalBytes;
    FileTime markerTime = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
    ThreadPoolExecutor executor;
    try (var server = MtConnectServer.start(directory, System::getenv)) {
      var config = server.opcUaServer().getConfig();
      var limits = config.getLimits();
      assertEquals(uint(1_000), limits.getMaxSubscriptions());
      assertEquals(uint(100), limits.getMaxSubscriptionsPerSession());
      assertEquals(uint(100_000), limits.getMaxMonitoredItems());
      assertEquals(uint(25_000), limits.getMaxMonitoredItemsPerSession());
      assertEquals(0.0, limits.getMinSupportedSampleRate());
      assertEquals(10.0, limits.getMinPublishingInterval());
      assertEquals(uint(100), limits.getMaxSessions());

      executor = assertInstanceOf(ThreadPoolExecutor.class, config.getExecutor());
      assertTrue(executor.allowsCoreThreadTimeOut());
      assertInstanceOf(
          ThreadPoolExecutor.CallerRunsPolicy.class, executor.getRejectedExecutionHandler());
      assertInstanceOf(LinkedBlockingQueue.class, executor.getQueue());
      assertEquals(4096, executor.getQueue().size() + executor.getQueue().remainingCapacity());

      originalBytes = Files.readAllBytes(der);
    }
    assertTrue(executor.isShutdown());

    // Restarting with an unchanged certificate must not rewrite server.der.
    Files.setLastModifiedTime(der, markerTime);
    try (var ignoredServer = MtConnectServer.start(directory, System::getenv)) {
      assertEquals(markerTime, Files.getLastModifiedTime(der));
      assertArrayEquals(originalBytes, Files.readAllBytes(der));
    }

    // A stale or modified server.der is overwritten with the active certificate bytes.
    Files.writeString(der, "stale");
    try (var ignoredServer = MtConnectServer.start(directory, System::getenv)) {
      assertArrayEquals(originalBytes, Files.readAllBytes(der));
    }
  }

  private NodeId checkModel(NodeId device, Snapshot initial) throws Exception {
    NodeId axes = child(child(device, "Components"), "Axes");
    NodeId x = child(child(axes, "Components"), "Linear[X]");
    NodeId position = child(x, "ActualPosition");
    assertEquals(new NodeId(instances, "agent/east/device/machine/item/xpos"), position);

    assertLink(device, NodeIds.HasTypeDefinition, 2015);
    assertLink(x, NodeIds.HasTypeDefinition, 2110);
    assertLink(position, NodeIds.HasTypeDefinition, 2429);
    assertLink(position, new NodeId(companion, 2680), 2309);
    assertLink(position, new NodeId(companion, 2683), 2480);
    assertEquals("xpos", read(child(position, "XmlId")));
    assertEquals("POSITION", read(child(position, "MTTypeName")));
    assertEquals("ACTUAL", read(child(position, "MTSubTypeName")));

    DataValue value = client.readValue(0, TimestampsToReturn.Both, position);
    assertEquals(12.5, value.value().value());
    assertEquals(new DateTime(initial.time()), value.sourceTime());
    assertNotNull(value.serverTime());

    var units = assertInstanceOf(ExtensionObject.class, read(child(position, "EngineeringUnits")));
    var eu = assertInstanceOf(EUInformation.class, units.decode(client.getStaticEncodingContext()));
    assertEquals(0x4d4d54, eu.getUnitId()); // UN/CEFACT MMT
    assertEquals("mm", eu.getDisplayName().getText());
    NodeId availability = child(device, "Availability");
    assertEquals(uint(0), read(availability));
    assertEquals("AVAILABLE", read(child(availability, "ValueAsText")));
    var labels = assertInstanceOf(LocalizedText[].class, read(child(availability, "EnumStrings")));
    assertEquals(
        List.of("AVAILABLE", "UNAVAILABLE"),
        Arrays.stream(labels).map(LocalizedText::getText).toList());

    // The client discovers the structures from the server, with no generated model registered.
    assertEquals(Map.of("X", 1.0, "Y", 2.0, "Z", 3.0), structure(child(x, "PathPosition"), 2909));
    assertEquals(
        Map.of("NativeCode", "P", "Text", "Part 1"), structure(child(device, "Message"), 2903));
    assertEquals(
        Map.of("AssetId", "tool-1", "AssetType", "CuttingTool"),
        structure(child(device, "AssetChanged"), 2745));

    var write = client.writeValues(List.of(position), List.of(new DataValue(new Variant(123.0))));
    assertTrue(write.get(0).isBad(), "MTConnect data must be read-only");
    return position;
  }

  private Map<String, Object> structure(NodeId node, int encoding) throws Exception {
    var extension = assertInstanceOf(ExtensionObject.class, read(node));
    assertEquals(new NodeId(companion, encoding), extension.getEncodingOrTypeId());
    return assertInstanceOf(
            DynamicStructType.class, extension.decode(client.getDynamicEncodingContext()))
        .getMembers();
  }

  private void checkFaultAndRecovery(ControlledAgent agent, NodeId device, NodeId assets)
      throws Exception {
    var fault = new Snapshot(1, 2, "20", true, false, false);
    agent.publish(fault);
    awaitPosition(20);

    NodeId alarm = child(device, "SystemCondition");
    eventually(
        () ->
            assertEquals(
                Set.of("X99", "Y55"), Set.of((String[]) read(child(alarm, "ActiveCodes")))));
    eventually(() -> assertTrue(children(assets).isEmpty()));

    // Amendment 1 §§8.4.6 and 9.4 use independent conditions, never branches.
    var active = events.conditions(fault, alarm, true);
    assertEquals(2, active.size());
    events.checkRefresh(device, active);

    var clear = new Snapshot(1, 3, "UNAVAILABLE", false, false, false);
    agent.publish(clear);
    awaitQuality(StatusCodes.Bad_NotConnected);
    eventually(
        () -> assertArrayEquals(new String[0], (String[]) read(child(alarm, "ActiveCodes"))));
    var normal = events.conditions(clear, alarm, false);
    assertEquals(
        active.keySet(),
        normal.keySet(),
        "A Normal without nativeCode must clear every active condition");
    events.checkRefresh(device, Map.of());

    agent.publish(new Snapshot(1, 4, "bad-number", false, false, false));
    awaitQuality(StatusCodes.Bad_DecodingError);
    agent.publish(new Snapshot(1, 5, "28", false, false, false));
    awaitPosition(28);
  }

  private OpcUaSubscription subscribe(NodeId position) throws Exception {
    var subscription = new OpcUaSubscription(client, 50.0);
    subscription.create();

    var dataItem = OpcUaMonitoredItem.newDataItem(position);
    dataItem.setSamplingInterval(25.0);
    dataItem.setQueueSize(uint(10));
    dataItem.setDataValueListener((item, value) -> changes.add(value));

    events = new ServerEvents(client, companion);
    var eventItem = events.monitoredItem();
    subscription.addMonitoredItems(List.of(dataItem, eventItem));
    subscription.synchronizeMonitoredItems();
    assertTrue(dataItem.getCreateResult().orElseThrow().isGood());
    assertTrue(eventItem.getCreateResult().orElseThrow().isGood());
    return subscription;
  }

  private void awaitQuality(long status) throws InterruptedException {
    awaitChange(v -> v.statusCode().value() == status, "status " + Long.toHexString(status));
  }

  private void awaitPosition(double expected) throws InterruptedException {
    awaitChange(
        v -> v.statusCode().isGood() && Double.valueOf(expected).equals(v.value().value()),
        "position " + expected);
  }

  private void awaitChange(Predicate<DataValue> check, String description)
      throws InterruptedException {
    DataValue value;
    do {
      value = changes.poll(10, SECONDS);
      assertNotNull(value, "Missing data notification for " + description);
    } while (!check.test(value));
  }

  private Object read(NodeId id) throws Exception {
    DataValue value = client.readValue(0, TimestampsToReturn.Both, id);
    assertTrue(value.statusCode().isGood(), id + " -> " + value);
    return value.value().value();
  }

  private void assertLink(NodeId source, NodeId type, int target) throws Exception {
    var expected = new NodeId(companion, target);
    var links = browse(source, type);
    assertTrue(
        links.stream().anyMatch(r -> r.getNodeId().equals(expected.expanded())),
        source + " -> " + links);
  }

  private NodeId child(NodeId node, String name) throws Exception {
    var children = children(node);
    return children.stream()
        .filter(r -> name.equals(r.getBrowseName().getName()))
        .findFirst()
        .orElseThrow(
            () ->
                new AssertionError(
                    "Missing "
                        + name
                        + " under "
                        + node
                        + ", saw "
                        + children.stream().map(ReferenceDescription::getBrowseName).toList()))
        .getNodeId()
        .toNodeIdOrThrow(client.getNamespaceTable());
  }

  private List<ReferenceDescription> children(NodeId node) throws Exception {
    return browse(node, NodeIds.HierarchicalReferences);
  }

  private List<ReferenceDescription> browse(NodeId node, NodeId type) throws Exception {
    var result =
        client.browse(
            new BrowseDescription(
                node,
                BrowseDirection.Forward,
                type,
                true,
                uint(0),
                uint(BrowseResultMask.All.getValue())));
    assertTrue(result.getStatusCode().isGood(), result.toString());
    return result.getReferences() == null ? List.of() : Arrays.asList(result.getReferences());
  }

  private static void eventually(Check check) throws Exception {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (true) {
      try {
        check.run();
        return;
      } catch (AssertionError error) {
        if (System.nanoTime() >= deadline) throw error;
        Thread.sleep(50);
      }
    }
  }

  @FunctionalInterface
  private interface Check {
    void run() throws Exception;
  }
}
