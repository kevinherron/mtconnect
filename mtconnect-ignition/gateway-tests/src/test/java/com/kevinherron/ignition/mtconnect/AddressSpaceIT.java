package com.kevinherron.ignition.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

class AddressSpaceIT extends GatewayTest {
  @Test
  void bothTreesResolveTheSameNodesWithoutAliasingIdenticalMachineIds() throws Exception {
    var left = mill.machine("left");
    var right = mill.machine("right");
    right.position("97.5");
    for (var machine : List.of(left, right)) {
      String name = machine == left ? "Mill A" : "Mill B";
      var resource = Gateway.configuration(name, machine.url());
      resource.withObject("/config/profile").put("browsePath", "Shop/Cell");
      gateway.create(resource);
      gateway.awaitStatus(name, "Connected");
    }

    var uris =
        Arrays.asList(assertInstanceOf(String[].class, ua.read(NodeIds.Server_NamespaceArray)));
    for (String uri : List.of(Ua.INSTANCES, Ua.MODEL)) {
      assertEquals(1, Collections.frequency(uris, uri));
      assertEquals(uris.indexOf(uri), ua.namespace(uri));
    }
    var metadata = ua.model(3630);
    edge(NodeIds.Server_Namespaces, NodeIds.HasComponent, metadata);
    // The published NamespaceMetadata retains the older URI. See comprehensive/DECISIONS.md.
    assertEquals(
        "http://opcfoundation.org/UA/MTConnect/2.0/", ua.read(ua.child(metadata, "NamespaceUri")));
    assertEquals("2.00.01", ua.read(ua.child(metadata, "NamespaceVersion")));

    var shop = ua.child(NodeIds.ObjectsFolder, "Devices", "Shop", "Cell");
    var mt = ua.child(NodeIds.ObjectsFolder, "MTConnectDevices");
    for (String suffix : List.of("A", "B")) {
      var agent = ua.id("agent/Mill%20" + suffix);
      String name = "Mill " + suffix;
      assertEquals(agent, ua.child(shop, name));
      assertEquals(agent, ua.child(mt, name));
      var machine = suffix.equals("A") ? left : right;
      var probe = machine.xml("probe");
      var current = machine.xml("current");
      var header = element(current, "Header");
      assertEquals(true, ua.read(ua.child(agent, "Connected")));
      assertEquals("2.0", ua.read(ua.child(agent, "SchemaVersion")));
      assertEquals(
          ulong(header.getAttribute("instanceId")), ua.read(ua.child(agent, "InstanceId")));
      assertEquals(
          ulong(header.getAttribute("nextSequence")), ua.read(ua.child(agent, "NextSequence")));
      assertInstanceOf(DateTime.class, ua.read(ua.child(agent, "LastContact")));
      var model = element(probe, "Device");
      var device = ua.child(agent, model.getAttribute("name"));
      String prefix = "agent/Mill%20" + suffix + "/device/" + model.getAttribute("uuid");
      assertEquals(ua.id(prefix), device);
      assertEquals(model.getAttribute("nativeName"), ua.read(ua.child(device, "NativeName")));
      edge(device, NodeIds.HasTypeDefinition, ua.model(2015));
      var axes = ua.child(device, "Components", "Axes");
      var x = ua.child(axes, "Components", "Linear[X]");
      edge(x, NodeIds.HasTypeDefinition, ua.model(2110));
      edge(NodeIds.Server, NodeIds.HasNotifier, device);
      edge(device, NodeIds.HasNotifier, axes);
      edge(axes, NodeIds.HasNotifier, x);
      edge(axes, ua.model(2672), x); // HasMTReference
      var pos = ua.child(x, "ActualPosition");
      var reading = reading(current, "xpos");
      assertEquals(ua.id(prefix + "/item/" + reading.getAttribute("dataItemId")), pos);
      edge(x, NodeIds.HasComponent, pos);
      edge(pos, NodeIds.HasTypeDefinition, ua.model(2429)); // MTSampleType
      edge(pos, ua.model(2680), ua.model(2309)); // HasMTClassType -> Position
      edge(pos, ua.model(2683), ua.model(2480)); // HasMTSubClassType -> Actual
      assertEquals(NodeIds.Double, ua.attribute(pos, AttributeId.DataType));
      assertEquals(-1, ua.attribute(pos, AttributeId.ValueRank));
      assertEquals(reading.getAttribute("subType"), ua.read(ua.child(pos, "MTSubTypeName")));
      var data = ua.value(pos);
      assertTrue(data.statusCode().isGood(), data.toString());
      assertEquals(Double.valueOf(reading.getTextContent()), data.value().value());
      assertEquals(
          new DateTime(Instant.parse(reading.getAttribute("timestamp"))), data.sourceTime());
      assertNotNull(data.serverTime());
      ua.readOnly(pos, 888.0);
      ua.readOnly(ua.child(agent, "Connected"), false);
    }
  }

  @Test
  void resolvesEngineeringMetadataAndDynamicallyDecodesThePublishedTypes() throws Exception {
    var source = mill.machine("types");
    gateway.create("Types", source.url());
    gateway.awaitStatus("Types", "Connected");
    var current = source.xml("current");
    var prefix = "agent/Types/device/mill-01/";
    var temp = ua.id(prefix + "item/temp");
    var motor = ua.id(prefix + "composition/motor");
    var system = ua.id(prefix + "item/system");
    edge(temp, ua.model(2687), motor); // HasMTComposition
    edge(temp, ua.model(2689), motor); // HasMTSource
    edge(system, ua.model(2689), temp);
    edge(temp, NodeIds.HasCondition, system);
    assertEquals("X_MOTOR_TEMP", ua.read(ua.child(temp, "SourceData")));
    var units = ua.units(temp);
    assertEquals("http://www.opcfoundation.org/UA/units/un/cefact", units.getNamespaceUri());
    assertEquals(0x43454c, units.getUnitId()); // UN/CEFACT CEL
    assertEquals("°C", units.getDisplayName().getText());
    assertEquals(
        new QualifiedName(0, "EngineeringUnits"),
        ua.attribute(ua.child(temp, "EngineeringUnits"), AttributeId.BrowseName));
    var bounds = assertInstanceOf(ExtensionObject.class, ua.read(ua.child(temp, "EURange")));
    var range = assertInstanceOf(Range.class, bounds.decode(ua.client.getStaticEncodingContext()));
    assertEquals(0.0, range.getLow());
    assertEquals(90.0, range.getHigh());
    assertEquals(0x4d4d54, ua.units(ua.id(prefix + "item/xpos")).getUnitId()); // MMT

    for (String name : List.of("availability", "execution")) {
      var item = ua.id(prefix + "item/" + name);
      edge(item, NodeIds.HasTypeDefinition, ua.model(2626));
      assertEquals(uint(0), ua.read(item));
      var word = reading(current, name).getTextContent();
      assertEquals(word, ua.read(ua.child(item, "ValueAsText")));
      var labels = assertInstanceOf(LocalizedText[].class, ua.read(ua.child(item, "EnumStrings")));
      assertEquals(word, labels[0].getText());
    }
    assertEquals(
        Integer.valueOf(reading(current, "count").getTextContent()),
        ua.read(ua.id(prefix + "item/count")));
    var coordinates = reading(current, "path").getTextContent().split(" ");
    assertEquals(
        Map.of(
            "X",
            Double.valueOf(coordinates[0]),
            "Y",
            Double.valueOf(coordinates[1]),
            "Z",
            Double.valueOf(coordinates[2])),
        structure(ua.id(prefix + "item/path"), 2909));
    var message = structure(ua.id(prefix + "item/message"), 2903);
    assertEquals(reading(current, "message").getTextContent(), message.get("Text"));
    assertNull(message.get("NativeCode"));
    var tool = reading(current, "tool");
    assertEquals(
        Map.of("AssetId", tool.getTextContent(), "AssetType", tool.getAttribute("assetType")),
        structure(ua.id(prefix + "item/tool"), 2745));
  }

  private Map<String, Object> structure(NodeId node, int encoding) throws Exception {
    var object = assertInstanceOf(ExtensionObject.class, ua.read(node));
    assertEquals(ua.model(encoding), object.getEncodingOrTypeId());
    return assertInstanceOf(
            DynamicStructType.class, object.decode(ua.client.getDynamicEncodingContext()))
        .getMembers();
  }

  private static Element element(Document doc, String name) {
    return (Element) doc.getElementsByTagNameNS("*", name).item(0);
  }

  private static Element reading(Document doc, String id) {
    var elements = doc.getElementsByTagName("*");
    for (int i = 0; i < elements.getLength(); i++) {
      var node = (Element) elements.item(i);
      if (id.equals(node.getAttribute("dataItemId"))) return node;
    }
    throw new AssertionError("No current reading for " + id);
  }

  private void edge(NodeId source, NodeId type, NodeId target) throws Exception {
    var refs = ua.browse(source, type);
    assertEquals(
        1,
        refs.stream()
            .filter(
                r -> type.equals(r.getReferenceTypeId()) && target.expanded().equals(r.getNodeId()))
            .count(),
        () -> source + " via " + type + " to " + target + ", found " + refs);
  }
}
