package com.kevinherron.ignition.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

class AssetIT extends GatewayTest {
  @Test
  void followsTheSameToolAndInsertCountersThroughReplacementAndRemoval() throws Exception {
    var source = mill.machine("tools");
    gateway.create("Tools", source.url());
    var agent = ua.id("agent/Tools");
    var count = ua.id("agent/Tools/property/AssetCount");
    eventually(() -> assertEquals(uint(1), ua.read(count)));

    var device = ua.child(agent, "Mill");
    var assets = ua.child(agent, "Assets");
    var tool = ua.child(assets, "CuttingTool[EM-12]");
    assertEquals(ua.id("agent/Tools/asset/EM-12"), tool);
    assertReference(device, ua.model(2672), tool); // HasMTReference
    assertReference(tool, NodeIds.HasTypeDefinition, ua.id("type/MTCuttingToolType"));
    assertEquals("EM-12", ua.read(ua.child(tool, "AssetId")));
    assertEquals("mill-01", ua.read(ua.child(tool, "DeviceUuid")));

    var life = ua.child(tool, "LifeCycle");
    var minutes = ua.child(life, "ToolLife[MINUTES]");
    assertEquals(ua.id("agent/Tools/asset/EM-12/LifeCycle/ToolLife/MINUTES"), minutes);
    assertReference(minutes, NodeIds.HasTypeDefinition, ua.id("type/MTToolLifeType"));
    assertArrayEquals(
        new String[] {"AVAILABLE"}, (String[]) ua.read(ua.child(life, "CutterStatus")));
    assertEquals("DOWN", ua.read(ua.child(minutes, "CountDirection")));
    assertEquals(120.0, ua.read(ua.child(minutes, "Initial")));
    assertEquals(10.0, ua.read(ua.child(minutes, "Limit")));
    var units = ua.units(minutes);
    assertEquals(0x4D494E, units.getUnitId()); // UN/CEFACT MIN
    assertEquals("min", units.getDisplayName().getText());
    ua.readOnly(minutes, 999.0);

    try (var assembly = ua.watch(minutes, 0)) {
      assertCounter(source.xml("assets"), "ToolLife", assembly.good(86.0));
      source.tool(72, 15);
      var modified = source.xml("assets");
      assertCounter(modified, "ToolLife", assembly.next());
      var item = ua.child(life, "CuttingItems", "CuttingItem[1]");
      assertEquals("insert-1", ua.read(ua.child(item, "ItemId")));
      var parts = ua.child(item, "ItemLife[PART_COUNT]");
      assertEquals("UP", ua.read(ua.child(parts, "CountDirection")));
      assertEquals(120.0, ua.read(ua.child(parts, "Warning")));
      try (var insert = ua.watch(parts, 0)) {
        assertCounter(modified, "ItemLife", insert.good(15.0));
        source.tool(69, 20);
        var changed = source.xml("assets");
        assertCounter(changed, "ToolLife", assembly.next());
        assertCounter(changed, "ItemLife", insert.next());

        for (int cycle = 0; cycle < 2; cycle++) {
          source.step("remove");
          assertNull(assembly.bad(StatusCodes.Bad_NodeIdUnknown).value().value());
          assertNull(insert.bad(StatusCodes.Bad_NodeIdUnknown).value().value());
          eventually(() -> assertEquals(uint(0), ua.read(count)));
          assertTrue(ua.browse(assets, NodeIds.Organizes).isEmpty());
          assertTrue(ua.browse(device, ua.model(2672)).isEmpty());
          assertEquals(
              0, source.xml("assets").getElementsByTagNameNS("*", "CuttingTool").getLength());

          source.tool(86 - cycle, cycle);
          var restored = source.xml("assets");
          assertCounter(restored, "ToolLife", assembly.good(86.0 - cycle));
          assertCounter(restored, "ItemLife", insert.good((double) cycle));
          eventually(() -> assertEquals(uint(1), ua.read(count)));
          assertReference(device, ua.model(2672), tool);
          assertEquals(
              minutes, ua.child(assets, "CuttingTool[EM-12]", "LifeCycle", "ToolLife[MINUTES]"));
        }
      }
    }
  }

  @Test
  void anIncompleteInventoryIsNeitherRemovalNorAnObservationOutage() throws Exception {
    var source = mill.machine("partial");
    source.tool(54, 29);
    gateway.create("Partial", source.url());
    var count = ua.id("agent/Partial/property/AssetCount");
    var connected = ua.id("agent/Partial/property/Connected");
    var minutes = ua.id("agent/Partial/asset/EM-12/LifeCycle/ToolLife/MINUTES");
    var identity = ua.id("agent/Partial/asset/EM-12/property/AssetId");
    var xml = ua.id("agent/Partial/asset/EM-12/property/Xml");
    eventually(() -> assertEquals(uint(1), ua.read(count)));

    try (var assembly = ua.watch(minutes, 0)) {
      var initial = assembly.good(54.0);
      source.step("partial");
      var partial = source.xml("assets");
      assertEquals(
          "1",
          ((Element) partial.getElementsByTagNameNS("*", "Header").item(0))
              .getAttribute("assetCount"));
      assertEquals(0, partial.getElementsByTagNameNS("*", "CuttingTool").getLength());
      assertNull(assembly.bad(StatusCodes.Bad_NoCommunication).value().value());
      eventually(
          () ->
              assertEquals(StatusCodes.Bad_NoCommunication, ua.value(count).statusCode().value()));
      assertEquals(StatusCodes.Bad_NoCommunication, ua.value(xml).statusCode().value());
      assertEquals("EM-12", ua.read(identity));
      assertEquals(true, ua.read(connected));
      gateway.awaitStatus("Partial", "Connected");
      source.position("9.75");
      eventually(
          () -> assertEquals(9.75, ua.read(ua.id("agent/Partial/device/mill-01/item/xpos"))));

      // A byte-for-byte identical tool must recover with its original timestamp.
      source.step("complete");
      assertEquals(initial.sourceTime(), assembly.good(54.0).sourceTime());
      eventually(() -> assertEquals(uint(1), ua.read(count)));
      assertTrue(ua.read(xml).toString().contains("EM-12"));

      source.step("offline");
      assembly.bad(StatusCodes.Bad_NoCommunication);
      assertEquals(false, ua.read(connected));
      source.tool(46, 32);
      source.step("online");
      assertCounter(source.xml("assets"), "ToolLife", assembly.good(46.0));
      eventually(() -> assertEquals(uint(1), ua.read(count)));
    }
  }

  // Recovery must precede both the HTTP client deadline and the fixture's response timeout.
  @Test
  @Timeout(30)
  void ignoresInventoryFetchedBeforeResynchronizationOfTheSameAgent() throws Exception {
    var source = mill.machine("delayed");
    gateway.create("Delayed", source.url(), 100, 60_000, 1 << 20);
    var position = ua.id("agent/Delayed/device/mill-01/item/xpos");
    var minutes = ua.id("agent/Delayed/asset/EM-12/LifeCycle/ToolLife/MINUTES");
    var cursor = ua.id("agent/Delayed/property/NextSequence");
    var connected = ua.id("agent/Delayed/property/Connected");
    eventually(() -> assertEquals(86.0, ua.read(minutes)));

    try (var assembly = ua.watch(minutes, 0)) {
      assembly.good(86.0);
      long initial = source.requests("assets");
      source.step("hold-assets");
      try {
        source.tool(72, 4);
        eventually(() -> assertEquals(initial + 1, source.requests("assets")));
        // Observation polling continues while the inventory response is held.
        source.position("17.25");
        eventually(() -> assertEquals(17.25, ua.read(position)));
        assertEquals(86.0, ua.read(minutes));

        source.step("offline");
        assembly.bad(StatusCodes.Bad_NoCommunication);
        source.tool(39, 42);
        source.step("online");
        eventually(
            () -> {
              assertEquals(ulong(source.sequence()), ua.read(cursor));
              assertEquals(true, ua.read(connected));
            });
        // The fresh request must reach the agent before the obsolete response is released.
        eventually(() -> assertTrue(source.requests("assets") >= initial + 2));
        assertEquals(StatusCodes.Bad_NoCommunication, ua.value(minutes).statusCode().value());
      } finally {
        source.step("release-assets");
      }
      // An old response from the same instance passes an instanceId-only check.
      // Reject even a transient Good 72 before the fresh inventory arrives.
      var restored = assembly.next();
      assertEquals(39.0, restored.value().value(), restored.toString());
      assertCounter(source.xml("assets"), "ToolLife", restored);
    }
  }

  private void assertReference(NodeId from, NodeId type, NodeId target) throws Exception {
    var targets = ua.browse(from, type).stream().map(ref -> ref.getNodeId()).toList();
    assertEquals(List.of(target.expanded()), targets, () -> from + " via " + type);
  }

  private static void assertCounter(Document assets, String element, DataValue report) {
    var tool = (Element) assets.getElementsByTagNameNS("*", "CuttingTool").item(0);
    var counter = tool.getElementsByTagNameNS("*", element).item(0);
    assertTrue(report.statusCode().isGood(), report.toString());
    assertEquals(Double.valueOf(counter.getTextContent()), report.value().value(), element);
    assertEquals(
        new DateTime(Instant.parse(tool.getAttribute("timestamp"))), report.sourceTime(), element);
  }
}
