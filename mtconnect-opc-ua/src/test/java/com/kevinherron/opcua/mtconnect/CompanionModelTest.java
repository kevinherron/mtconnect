package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CompanionModelTest {
  private OpcUaServer server;
  private MtConnectNamespace namespace;

  @BeforeAll
  void start(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(
                    new org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine(
                        dir.toFile())))
            .build();
    server = new OpcUaServer(config, profile -> null);
    server.getNamespaceTable().add("urn:test:unrelated");
    namespace = MtConnectNamespace.create(server);
    namespace.startup();
    server.getEventFactory().startup();
  }

  @AfterAll
  void close() {
    namespace.shutdown();
    server.shutdown().join();
  }

  @Test
  void allPublishedTypesAndGeneratedIdentifiersResolveAgainstTheRemappedNodeSet() throws Exception {
    var types = new HashSet<NodeId>();
    try (var xml = getClass().getResourceAsStream("/Opc.Ua.MTConnect.NodeSet2.xml")) {
      var reader = XMLInputFactory.newFactory().createXMLStreamReader(xml);
      while (reader.hasNext()) {
        if (reader.next() != XMLStreamConstants.START_ELEMENT) {
          continue;
        }
        String id = reader.getAttributeValue(null, "NodeId");
        if (id == null) {
          continue;
        }
        var expected =
            new NodeId(namespace.getNamespaceIndex(), uint(Integer.parseInt(id.substring(7))));
        var actual = namespace.getNodeManager().get(expected);
        assertNotNull(actual, id);
        assertEquals("UA" + actual.getNodeClass(), reader.getLocalName());
        String name = reader.getAttributeValue(null, "BrowseName").replaceFirst("^1:", "");
        assertEquals(name, actual.getBrowseName().getName(), id);
        if (reader.getLocalName().endsWith("Type")) {
          assertTrue(types.add(expected));
        }
      }
      reader.close();
    }
    assertEquals(277, types.size());
    var generated = new HashSet<NodeId>();
    for (var field : MtConnectNodeIds.class.getFields()) {
      var expanded = (ExpandedNodeId) field.get(null);
      var id = expanded.toNodeIdOrThrow(server.getNamespaceTable());
      assertTrue(generated.add(id), field.getName());
      assertTrue(namespace.getNodeManager().containsNode(id), field.getName());
    }
    assertTrue(generated.containsAll(types));
    assertEquals(
        uint(2955),
        MtConnectNodeIds.AvailabilityDataType_EnumStrings.toNodeIdOrThrow(
                server.getNamespaceTable())
            .getIdentifier());
  }
}
