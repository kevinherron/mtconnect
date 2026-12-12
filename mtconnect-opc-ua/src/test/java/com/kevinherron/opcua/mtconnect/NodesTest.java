package com.kevinherron.opcua.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NodesTest {
  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
  private CompanionModel model;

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
  }

  @AfterAll
  void close() {
    space.shutdown();
    namespace.shutdown();
    server.shutdown().join();
  }

  @Test
  void segmentUsesAsciiFastPathAndMatchesUrlEncodingOtherwise() {
    for (String safe : List.of("", "Mill_1.axis-A*9", "A".repeat(512))) {
      assertSame(safe, Nodes.segment(safe));
    }

    for (String unsafe : List.of("Mill/1", "a b", "~hash", "a+b", "2-4,6", "x:y", "café", "αβγ")) {
      String expected = URLEncoder.encode(unsafe, StandardCharsets.UTF_8).replace("+", "%20");
      assertEquals(expected, Nodes.segment(unsafe), unsafe);
    }

    String overLimitAscii = "a".repeat(513);
    String hashed = Nodes.segment(overLimitAscii);
    assertTrue(hashed.startsWith("~"));
    assertEquals(65, hashed.length());
    assertEquals("%7E" + hashed.substring(1), Nodes.segment(hashed));

    String overLimitEncoded = " ".repeat(200);
    String hashedEncoded = Nodes.segment(overLimitEncoded);
    assertTrue(hashedEncoded.startsWith("~"));
    assertEquals(65, hashedEncoded.length());
  }

  @Test
  void installDiffsReferencesWithoutDuplicatesAndPreservesRetainedTypeDefinitions() {
    var live = space.getNodeManager();
    var rootId = new NodeId(space.getNamespaceIndex(), "diff/root");

    var first = new Nodes(space, model);
    var root1 = first.object("diff/root", first.local("root"), NodeIds.FolderType, false);
    var retained1 =
        first.variable(
            "diff/a", first.local("a"), NodeIds.BaseDataVariableType, NodeIds.Int32, false);
    var kept1 = first.object("diff/b", first.local("b"), NodeIds.BaseObjectType, false);
    var removed1 = first.object("diff/c", first.local("c"), NodeIds.BaseObjectType, false);
    first.link(root1.getNodeId(), NodeIds.Organizes, retained1.getNodeId());
    first.link(root1.getNodeId(), NodeIds.Organizes, kept1.getNodeId());
    first.link(root1.getNodeId(), NodeIds.Organizes, removed1.getNodeId());
    first.install(null);

    assertTrue(live.getReferences(NodeIds.PropertyType).isEmpty());
    assertTrue(live.getReferences(NodeIds.FolderType).isEmpty());
    assertTrue(noInverseTypeDefinitions(NodeIds.BaseDataVariableType));
    assertTrue(noInverseTypeDefinitions(NodeIds.BaseObjectType));
    assertEquals(1, countReference(rootId, NodeIds.Organizes, retained1.getNodeId(), true));
    assertEquals(1, countReference(retained1.getNodeId(), NodeIds.Organizes, rootId, false));

    // Replace graph: retain `a`, keep `b`, remove `c`, add `d`.
    var second = new Nodes(space, model);
    var root2 = second.object("diff/root", second.local("root"), NodeIds.FolderType, false);
    var retained2 =
        second.retainVariable(
            first, "diff/a", second.local("a"), NodeIds.BaseDataVariableType, NodeIds.Int32, false);
    assertSame(retained1, retained2);
    var kept2 = second.object("diff/b", second.local("b"), NodeIds.BaseObjectType, false);
    var added2 = second.object("diff/d", second.local("d"), NodeIds.BaseObjectType, false);
    second.link(root2.getNodeId(), NodeIds.Organizes, retained2.getNodeId());
    second.link(root2.getNodeId(), NodeIds.Organizes, kept2.getNodeId());
    second.link(root2.getNodeId(), NodeIds.Organizes, added2.getNodeId());
    second.install(first);

    assertEquals(1, countReference(rootId, NodeIds.Organizes, retained2.getNodeId(), true));
    assertEquals(1, countReference(retained2.getNodeId(), NodeIds.Organizes, rootId, false));
    assertEquals(1, countReference(rootId, NodeIds.Organizes, kept2.getNodeId(), true));
    assertEquals(1, countReference(rootId, NodeIds.Organizes, added2.getNodeId(), true));
    assertEquals(0, countReference(rootId, NodeIds.Organizes, removed1.getNodeId(), true));
    assertFalse(live.containsNode(removed1.getNodeId()));
    assertTrue(live.getReferences(removed1.getNodeId()).isEmpty());
    assertEquals(
        1,
        countReference(
            retained2.getNodeId(), NodeIds.HasTypeDefinition, NodeIds.BaseDataVariableType, true));
    assertTrue(noInverseTypeDefinitions(NodeIds.BaseDataVariableType));

    // A third generation can still retain `a` because typeDefinitions were carried forward.
    var third = new Nodes(space, model);
    var retained3 =
        third.retainVariable(
            second, "diff/a", third.local("a"), NodeIds.BaseDataVariableType, NodeIds.Int32, false);
    assertSame(retained1, retained3);
    third.install(second);

    assertTrue(live.containsNode(retained3.getNodeId()));
    assertFalse(live.containsNode(rootId));
    assertFalse(live.containsNode(kept2.getNodeId()));
    assertFalse(live.containsNode(added2.getNodeId()));
    assertEquals(
        1,
        countReference(
            retained3.getNodeId(), NodeIds.HasTypeDefinition, NodeIds.BaseDataVariableType, true));

    third.remove();
    assertFalse(live.containsNode(retained3.getNodeId()));
    assertTrue(live.getReferences(retained3.getNodeId()).isEmpty());
    assertTrue(live.getReferences(rootId).isEmpty());
  }

  @Test
  void retainedAndNewNodesShareOneIdIndex() {
    var original = new Nodes(space, model);
    var node = original.object("duplicate", original.local("Obj"), NodeIds.FolderType, false);
    original.install(null);
    try {
      var next = original.newGroup();
      assertSame(
          node,
          next.retainObject(
              original, "duplicate", node.getBrowseName(), NodeIds.FolderType, false));
      assertTrue(next.contains(node.getNodeId()));
      assertThrows(
          IllegalArgumentException.class,
          () -> next.object("duplicate", node.getBrowseName(), NodeIds.BaseObjectType, false));
    } finally {
      original.remove();
    }
    assertFalse(original.contains(node.getNodeId()));
  }

  @Test
  void retainObjectMatchesIdentityTypeBrowseNameAndNotifierAcrossGenerations() {
    var live = space.getNodeManager();

    var first = new Nodes(space, model);
    var obj1 = first.object("ret/obj", first.local("Obj"), NodeIds.FolderType, false);
    var notifier1 = first.object("ret/not", first.local("Not"), NodeIds.BaseObjectType, true);
    var var1 =
        first.variable(
            "ret/var", first.local("Var"), NodeIds.BaseDataVariableType, NodeIds.String, false);
    first.install(null);

    var second = new Nodes(space, model);
    // Mismatched BrowseName, TypeDefinition, EventNotifier, or NodeClass must return null.
    assertNull(
        second.retainObject(first, "ret/obj", second.local("Other"), NodeIds.FolderType, false));
    assertNull(
        second.retainObject(first, "ret/obj", second.local("Obj"), NodeIds.BaseObjectType, false));
    assertNull(
        second.retainObject(first, "ret/obj", second.local("Obj"), NodeIds.FolderType, true));
    assertNull(
        second.retainObject(
            first, "ret/var", second.local("Var"), NodeIds.BaseDataVariableType, false));

    var obj2 =
        second.retainObject(first, "ret/obj", second.local("Obj"), NodeIds.FolderType, false);
    var notifier2 =
        second.retainObject(first, "ret/not", second.local("Not"), NodeIds.BaseObjectType, true);
    assertSame(obj1, obj2);
    assertSame(notifier1, notifier2);
    second.install(first);

    assertTrue(live.containsNode(obj2.getNodeId()));
    assertTrue(live.containsNode(notifier2.getNodeId()));
    assertFalse(live.containsNode(var1.getNodeId()));
    assertEquals(
        1, countReference(obj2.getNodeId(), NodeIds.HasTypeDefinition, NodeIds.FolderType, true));
    assertTrue(noInverseTypeDefinitions(NodeIds.FolderType));

    // Third generation still retains the same object instance.
    var third = new Nodes(space, model);
    var obj3 = third.retainObject(second, "ret/obj", third.local("Obj"), NodeIds.FolderType, false);
    assertSame(obj1, obj3);
    third.install(second);

    third.remove();
    assertFalse(live.containsNode(obj3.getNodeId()));
    assertNull(
        new Nodes(space, model)
            .retainObject(third, "ret/obj", third.local("Obj"), NodeIds.FolderType, false));
  }

  @Test
  void namesPascalHandlesColonsUnderscoresPhAndUnicode() {
    assertEquals("", Names.pascal(null));
    assertEquals("", Names.pascal(""));
    assertEquals("", Names.pascal("v:"));
    assertEquals("", Names.pascal("___"));
    assertEquals("PH", Names.pascal("PH"));
    assertEquals("WaterPH", Names.pascal("WATER_PH"));
    assertEquals("PH", Names.pascal("v:PH"));
    assertEquals("Ph", Names.pascal("ph"));
    assertEquals("FooBar", Names.pascal("_FOO__BAR_"));
    assertEquals("PathFeedrateOverride", Names.pascal("PATH_FEEDRATE_OVERRIDE"));
    assertEquals("Availability", Names.pascal("v:AVAILABILITY"));
    assertEquals("Café", Names.pascal("CAFÉ"));
  }

  private long countReference(NodeId source, NodeId type, NodeId target, boolean forward) {
    var expected = new Reference(source, type, target.expanded(), forward);
    return space.getNodeManager().getReferences(source).stream().filter(expected::equals).count();
  }

  private boolean noInverseTypeDefinitions(NodeId typeId) {
    return space.getNodeManager().getReferences(typeId).stream()
        .noneMatch(r -> !r.isForward() && r.getReferenceTypeId().equals(NodeIds.HasTypeDefinition));
  }
}
