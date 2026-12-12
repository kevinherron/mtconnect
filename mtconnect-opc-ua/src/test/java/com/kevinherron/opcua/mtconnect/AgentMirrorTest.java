package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.MtConnectXml;
import com.kevinherron.mtconnect.Streams;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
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

  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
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
    space = new InstanceSpace(server);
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
}
