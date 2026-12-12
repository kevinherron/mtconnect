package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.Assets;
import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.MtConnectXml;
import com.kevinherron.mtconnect.Streams;
import com.kevinherron.opcua.mtconnect.model.server.objects.MTConditionEventTypeNode;
import com.kevinherron.opcua.mtconnect.model.types.AssetEventDataType;
import com.kevinherron.opcua.mtconnect.model.types.QualifierDataType;
import com.kevinherron.opcua.mtconnect.model.types.ThreeSpaceSampleDataType;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.EventListener;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.AttributeObserver;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CompanionModelTest {
  private static final String ROOT = "agent/test/device/Mill%2F1";
  private static final String PROBE =
      """
      <MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.5" xmlns:v="urn:vendor">
        <Header instanceId="1"/>
        <Devices><Device id="d" name="Mill" uuid="Mill/1">
          <Description manufacturer="Maker" model="ZX">Mill One</Description>
          <Configuration><SensorConfiguration>
            <FirmwareVersion>v4</FirmwareVersion>
            <CalibrationDate>2026-01-01</CalibrationDate>
            <NextCalibrationDate>2027-01-01+02:00</NextCalibrationDate>
            <Channels><Channel number="2" name="External"/></Channels>
          </SensorConfiguration></Configuration>
          <DataItems>
            <DataItem id="mode" type="ROTARY_MODE" category="EVENT">
              <Constraints><Value>SPINDLE</Value></Constraints>
            </DataItem>
            <DataItem id="asset" type="ASSET_CHANGED" category="EVENT"/>
            <DataItem id="message" type="MESSAGE" category="EVENT"/>
            <DataItem id="count" type="PART_COUNT" category="EVENT"/>
            <DataItem id="availability" type="AVAILABILITY" category="EVENT"/>
            <DataItem id="ohms" type="RESISTANCE" category="SAMPLE" units="OHM"/>
            <DataItem id="work" type="WORKHOLDING_ID" category="EVENT"/>
            <DataItem id="interface" type="OPEN_DOOR" category="EVENT"/>
            <DataItem id="extension" type="v:AVAILABILITY" category="EVENT"/>
            <DataItem id="series" type="AMPERAGE" category="SAMPLE" units="AMPERE"
              statistic="AVERAGE" sampleRate="4" representation="TIME_SERIES">
              <ResetTrigger>MANUAL</ResetTrigger>
            </DataItem>
            <DataItem id="variable" type="AMPERAGE" category="SAMPLE" units="AMPERE"
              representation="TIME_SERIES"/>
            <DataItem id="jog" type="PATH_FEEDRATE_OVERRIDE" category="EVENT" subType="JOG"/>
            <DataItem id="length" type="LENGTH" subType="USEABLE" category="SAMPLE" units="MILLIMETER"/>
            <DataItem id="vector" type="PATH_POSITION" category="SAMPLE" units="MILLIMETER_3D"/>
            <DataItem id="dataset" type="VARIABLE" representation="DATA_SET" category="EVENT"/>
          </DataItems>
          <Components><Axes id="axes"><Components>
            <Linear id="x" name="X">
              <DataItems>
                <DataItem id="warning" category="CONDITION" type="TEMPERATURE" compositionId="motor">
                  <Source dataItemId="temp"/>
                </DataItem>
                <DataItem id="temp" category="SAMPLE" type="TEMPERATURE" units="CELSIUS"
                  subType="ACTUAL" compositionId="motor">
                  <Constraints><v:Minimum>-10</v:Minimum><Minimum>5</Minimum><Maximum>55</Maximum></Constraints>
                  <v:Filters><v:Filter type="MINIMUM_DELTA">25</v:Filter></v:Filters>
                  <Filters><Filter type="MINIMUM_DELTA">0.2</Filter></Filters>
                </DataItem>
              </DataItems>
              <Compositions><Composition id="motor" type="MOTOR"/></Compositions>
              <References><ComponentRef idRef="y"/></References>
            </Linear>
            <Linear id="y" name="Y"/>
          </Components></Axes></Components>
        </Device></Devices>
      </MTConnectDevices>
      """;

  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
  private CompanionModel model;
  private DeviceGraph graph;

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

  @BeforeEach
  void map() throws IOException {
    graph = build(PROBE);
    graph.install(null);
  }

  @AfterEach
  void remove() {
    graph.remove();
    assertTrue(space.getNodeManager().getReferences(NodeIds.Server).isEmpty());
  }

  private DeviceGraph build(String xml) throws IOException {
    var devices = (Devices) MtConnectXml.parse(input(xml));
    return new DeviceGraph(new Nodes(space, model), "agent/test", devices);
  }

  private static ByteArrayInputStream input(String xml) {
    return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static Streams streams(String body) throws IOException {
    String xml =
        """
        <MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.5">
          <Header instanceId="1" nextSequence="9" creationTime="2025-01-01T00:00:05Z"/>
          <Streams><DeviceStream uuid="Mill/1"><ComponentStream componentId="d">
            %s
          </ComponentStream></DeviceStream></Streams>
        </MTConnectStreams>
        """
            .formatted(body.replace(" at ", " timestamp=\"2025-01-01T00:00:01Z\" "));
    return (Streams) MtConnectXml.parse(input(xml));
  }

  private UaNode node(String suffix) {
    var node =
        space.getNodeManager().get(new NodeId(space.getNamespaceIndex(), ROOT + "/" + suffix));
    assertNotNull(node, suffix);
    return node;
  }

  private UaVariableNode variable(String suffix) {
    return (UaVariableNode) node("item/" + suffix);
  }

  private Object value(String suffix) {
    return variable(suffix).getValue().value().value();
  }

  private void reference(String source, NodeId type, NodeId target) {
    var matches =
        space.getNodeManager().getReferences(node(source).getNodeId()).stream()
            .filter(
                r ->
                    r.isForward()
                        && r.getReferenceTypeId().equals(type)
                        && r.getTargetNodeId().equals(target.expanded()))
            .count();
    assertEquals(1, matches, source + " -> " + target);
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
          assertEquals(expected, model.id(name));
          if (model.isA(expected, "MTControlledVocabEventClassType") && !name.startsWith("MT")) {
            assertFalse(model.enumeration(expected).isEmpty(), name);
          }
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

  @Test
  void resolvesForwardReferencesWithCorrectNamespacesAndTypes() {
    assertEquals("Linear[X]", node("component/x").getBrowseName().getName());
    assertEquals("MotorActualTemperature", variable("temp").getBrowseName().getName());
    assertEquals("MotorTemperatureCondition", node("item/warning").getBrowseName().getName());
    assertEquals("AverageAmperageTimeSeries", variable("series").getBrowseName().getName());
    reference("component/x", NodeIds.HasTypeDefinition, model.id("LinearType"));
    reference("component/x", model.id("HasMTReference"), node("component/y").getNodeId());
    reference("component/axes", NodeIds.HasNotifier, node("component/x").getNodeId());
    reference("item/warning", model.id("HasMTSource"), variable("temp").getNodeId());
    reference("item/temp", NodeIds.HasCondition, node("item/warning").getNodeId());
    reference("item/temp", model.id("HasMTComposition"), node("composition/motor").getNodeId());
    reference("item/temp", model.id("HasMTSubClassType"), model.id("ActualSubClassType"));
    reference("item/temp", model.id("HasMTClassType"), model.id("TemperatureClassType"));
    reference("item/ohms", model.id("HasMTClassType"), model.id("ResistenceClassType"));
    reference("item/work", model.id("HasMTClassType"), model.id("WorkholdingClassType"));
    assertEquals(2, value("temp/property/Category"));
    assertEquals(0.2f, value("temp/property/MinimumDeltaFilter"));
    assertEquals(new Range(5.0, 55.0), value("temp/property/EURange"));
    assertEquals(4408652, ((EUInformation) value("temp/property/EngineeringUnits")).getUnitId());
    assertEquals(
        0,
        variable("temp/property/EngineeringUnits").getBrowseName().getNamespaceIndex().intValue());
    assertEquals(
        namespace.getNamespaceIndex(),
        variable("temp/property/Category").getBrowseName().getNamespaceIndex());
  }

  @Test
  void followsEnumerationsAndDoesNotReinterpretVendorVocabularies() throws IOException {
    graph.apply(
        streams(
            """
        <Events>
          <Availability at sequence="1" dataItemId="availability">AVAILABLE</Availability>
          <OpenDoor at sequence="2" dataItemId="interface">READY</OpenDoor>
          <Availability at sequence="3" dataItemId="extension">CUSTOM</Availability>
        </Events>
        """),
        true);
    assertEquals(uint(0), value("availability"));
    assertEquals(uint(5), value("interface"));
    var labels = (LocalizedText[]) value("interface/property/EnumStrings");
    assertEquals(LocalizedText.NULL_VALUE, labels[3]);
    assertEquals("READY", labels[5].getText());
    assertEquals("CUSTOM", value("extension"));
    graph.apply(
        streams(
            """
        <Events><OpenDoor at sequence="4" dataItemId="interface">FUTURE</OpenDoor></Events>
        """),
        false);
    assertEquals(StatusCodes.Bad_OutOfRange, variable("interface").getValue().statusCode().value());
    assertEquals("FUTURE", value("interface/property/ValueAsText"));
  }

  @Test
  void expandsTimeSeriesInOrderAndMarksTheReset() throws IOException {
    var points = new ArrayList<DataValue>();
    variable("series")
        .addAttributeObserver(
            (node, id, value) -> {
              if (id == AttributeId.Value) {
                points.add((DataValue) value);
              }
            });
    graph.apply(
        streams(
            """
        <Samples><AmperageTimeSeries at dataItemId="series" sequence="1" resetTriggered="MANUAL"
            sampleCount="3">1 2 4</AmperageTimeSeries>
          <PathPosition at dataItemId="vector" sequence="2">3 7</PathPosition>
        </Samples>
        """),
        false);
    assertEquals(List.of(1.0, 2.0, 4.0), points.stream().map(p -> p.value().value()).toList());
    assertEquals(
        new DateTime(Instant.parse("2025-01-01T00:00:00.500Z")), points.get(0).sourceTime());
    assertEquals(new DateTime(Instant.parse("2025-01-01T00:00:01Z")), points.get(2).sourceTime());
    assertEquals(1L << 14, points.get(0).statusCode().value());
    assertEquals(4, value("series/property/ResetTriggeredReason"));
    var vector = assertInstanceOf(ThreeSpaceSampleDataType.class, value("vector"));
    assertEquals(7, vector.getY());
    assertTrue(Double.isNaN(vector.getZ()));
  }

  @Test
  void calibrationDatesRespectExplicitOffsetsAndDefaultToUtc() {
    var current = (UaVariableNode) node("Configuration/property/CalibrationDate");
    var next = (UaVariableNode) node("Configuration/property/NextCalibrationDate");
    assertEquals(NodeIds.UtcTime, current.getDataType());
    assertEquals(
        new DateTime(Instant.parse("2026-01-01T00:00:00Z")), current.getValue().value().value());
    assertEquals(
        new DateTime(Instant.parse("2026-12-31T22:00:00Z")), next.getValue().value().value());
  }

  @Test
  void publishesEffectiveRatesAndResolvesPublishedSpellings() throws IOException {
    reference("item/jog", model.id("HasMTSubClassType"), model.id("JobSubClassType"));
    reference("item/length", model.id("HasMTSubClassType"), model.id("UasbleSubClassType"));
    graph.apply(
        streams(
            """
            <Samples>
              <AmperageTimeSeries at dataItemId="variable" sequence="1" sampleRate="25" sampleCount="2">1 1</AmperageTimeSeries>
              <AmperageTimeSeries at dataItemId="series" sequence="2" sampleRate="50" sampleCount="2">2 3</AmperageTimeSeries>
            </Samples>
            """),
        false);
    assertEquals(25.0, value("variable/property/SampleRate"));
    assertEquals(50.0, value("series/property/SampleRate"));

    graph.apply(
        streams(
            """
            <Samples>
              <AmperageTimeSeries at dataItemId="series" sequence="3" sampleCount="2">3 4</AmperageTimeSeries>
            </Samples>
            """),
        false);
    assertEquals(4.0, value("series/property/SampleRate"));
  }

  @Test
  void distinguishesExplicitConditionDataFromTransportLoss() throws IOException {
    record Notification(
        String measuredId,
        String message,
        String comment,
        String code,
        String severity,
        long quality) {}

    var events = new ArrayList<Notification>();
    EventListener listener =
        node -> {
          var alarm = (MTConditionEventTypeNode) node;
          events.add(
              new Notification(
                  alarm.getDataItemId(),
                  alarm.getMessage().getText(),
                  alarm.getComment().getText(),
                  alarm.getNativeCode(),
                  alarm.getNativeSeverity(),
                  alarm.getQuality().value()));
        };
    server.getEventNotifier().register(listener);
    try {
      graph.apply(
          streams(
              """
              <Condition>
                <Warning at sequence="1" dataItemId="warning" nativeCode="A">Hot</Warning>
                <Unavailable at sequence="2" dataItemId="warning" nativeCode="A" nativeSeverity="7">Unplugged</Unavailable>
                <Fault at sequence="3" dataItemId="warning" nativeCode="B">Hotter</Fault>
              </Condition>
              """),
          false);
      graph.disconnected();
      assertEquals(4, events.size());
      assertEquals(
          new Notification(
              "temp", "Unplugged", "Unplugged", "A", "7", StatusCodes.Bad_NotConnected),
          events.get(1));
      assertEquals(
          new Notification("temp", "", "", null, null, StatusCodes.Bad_NoCommunication),
          events.get(3));
    } finally {
      server.getEventNotifier().unregister(listener);
    }
  }

  @Test
  void codedUnavailableDisablesOtherActivationsWithoutCopyingItsMetadata() throws IOException {
    record Event(
        NodeId id,
        int previous,
        int severity,
        String message,
        String code,
        String nativeSeverity,
        QualifierDataType qualifier,
        long quality) {}

    var events = new ArrayList<Event>();
    EventListener listener =
        node -> {
          var alarm = (MTConditionEventTypeNode) node;
          events.add(
              new Event(
                  alarm.getNodeId(),
                  alarm.getLastSeverity().intValue(),
                  alarm.getSeverity().intValue(),
                  alarm.getMessage().getText(),
                  alarm.getNativeCode(),
                  alarm.getNativeSeverity(),
                  alarm.getQualifier(),
                  alarm.getQuality().value()));
        };
    server.getEventNotifier().register(listener);
    try {
      graph.apply(
          streams(
              """
              <Condition>
                <Warning at sequence="1" dataItemId="warning" nativeCode="B">Warm</Warning>
                <Warning at sequence="2" dataItemId="warning" nativeCode="A">Hot</Warning>
                <Fault at sequence="3" dataItemId="warning" nativeCode="A">Hotter</Fault>
                <Unavailable at sequence="4" dataItemId="warning" nativeCode="A"
                  nativeSeverity="7" qualifier="LOW">Unplugged</Unavailable>
              </Condition>
              """),
          false);
    } finally {
      server.getEventNotifier().unregister(listener);
    }

    var a = new NodeId(space.getNamespaceIndex(), ROOT + "/item/warning/condition/A");
    var b = new NodeId(space.getNamespaceIndex(), ROOT + "/item/warning/condition/B");
    long offline = StatusCodes.Bad_NotConnected;
    assertEquals(
        List.of(
            new Event(b, 0, 500, "Warm", "B", null, null, 0),
            new Event(a, 0, 500, "Hot", "A", null, null, 0),
            new Event(a, 500, 1000, "Hotter", "A", null, null, 0),
            new Event(a, 1000, 0, "Unplugged", "A", "7", QualifierDataType.Low, offline),
            new Event(b, 500, 0, "", null, null, null, offline)),
        events);
    for (String property : List.of("State", "ActiveCodes")) {
      var summary = variable("warning/property/" + property).getValue();
      assertEquals(offline, summary.statusCode().value());
      assertNull(summary.value().value());
      assertEquals(Instant.parse("2025-01-01T00:00:01Z"), summary.sourceTime().getJavaInstant());
    }
  }

  @Test
  void mergesAndResetsDataSetState() throws IOException {
    graph.apply(
        streams(
            """
        <Events><VariableDataSet at sequence="1" dataItemId="dataset">
          <Entry key="A">10</Entry><Entry key="B">20</Entry>
        </VariableDataSet></Events>
        """),
        true);
    graph.apply(
        streams(
            """
        <Events><VariableDataSet at sequence="2" dataItemId="dataset">
          <Entry key="A" removed="true"/><Entry key="C">30</Entry>
        </VariableDataSet></Events>
        """),
        false);
    assertFalse(value("dataset").toString().contains(">10<"));
    assertTrue(value("dataset").toString().contains(">20<"));
    assertTrue(value("dataset").toString().contains(">30<"));
    graph.apply(
        streams(
            """
        <Events><VariableDataSet at sequence="3" dataItemId="dataset" resetTriggered="MANUAL">
          <Entry key="Z">99</Entry>
        </VariableDataSet></Events>
        """),
        false);
    assertFalse(value("dataset").toString().contains(">20<"));
  }

  @Test
  void aReplacementRemovesObsoleteReferencesWithoutDuplicatingRetainedNodes() throws IOException {
    var oldId = variable("temp").getNodeId();
    var removed = node("component/y").getNodeId();
    var replacement = build(PROBE.replace("<Linear id=\"y\" name=\"Y\"/>", ""));
    replacement.install(graph);
    graph = replacement;
    assertFalse(space.getNodeManager().containsNode(removed));
    assertTrue(space.getNodeManager().getReferences(removed).isEmpty());
    assertEquals(oldId, variable("temp").getNodeId());
    reference("component/x", NodeIds.HasComponent, oldId);
  }

  @Test
  void restrictedAgentEventsStayOffTheServerNotifier() throws IOException {
    var options =
        new MtConnectBinding.AgentOptions(Optional.empty(), node -> {}, Optional::isPresent);
    var restricted =
        new DeviceGraph(
            new Nodes(space, model, options).newGroup(),
            "agent/restricted",
            (Devices) MtConnectXml.parse(input(PROBE)));
    var observations =
        streams(
            """
            <Events><Message at sequence="1" dataItemId="message">Change tool</Message></Events>
            <Condition><Warning at sequence="2" dataItemId="warning" nativeCode="A">Hot</Warning></Condition>
            """);

    var messages = new ArrayList<String>();
    EventListener listener = event -> messages.add(event.getMessage().getText());
    restricted.install(null);
    server.getEventNotifier().register(listener);
    try {
      restricted.apply(observations, true);
      assertTrue(messages.isEmpty());

      graph.apply(observations, true);
      assertEquals(List.of("Change tool", "Hot"), messages);
    } finally {
      server.getEventNotifier().unregister(listener);
      restricted.remove();
    }
  }

  @Test
  void retiresOnlyMissingActivationsAndDisablesOutstandingConditions() throws IOException {
    record Event(
        NodeId id, String text, Instant time, boolean retained, boolean enabled, long quality) {}
    var events = new ArrayList<Event>();
    EventListener listener =
        node -> {
          var alarm = (MTConditionEventTypeNode) node;
          events.add(
              new Event(
                  alarm.getNodeId(),
                  alarm.getMessage().getText(),
                  alarm.getTime().getJavaInstant(),
                  alarm.getRetain(),
                  alarm.getEnabledStateNode().getId(),
                  alarm.getQuality().value()));
        };
    server.getEventNotifier().register(listener);
    try {
      graph.apply(
          streams(
              """
        <Condition>
          <Warning at sequence="1" dataItemId="warning" nativeCode="A">First</Warning>
          <Fault at sequence="2" dataItemId="warning" nativeCode="A" conditionId="B">Second</Fault>
        </Condition>
        """),
          true);
      assertEquals(2, events.size());
      var first = events.get(0).id();
      var second = events.get(1).id();
      assertNotEquals(first, second);
      assertArrayEquals(new String[] {"A", "B"}, (String[]) value("warning/property/ActiveCodes"));

      graph.apply(
          streams(
              """
        <Condition>
          <Fault at sequence="2" dataItemId="warning" nativeCode="A" conditionId="B">Second</Fault>
        </Condition>
        """),
          true);
      assertEquals(
          new Event(first, "", Instant.parse("2025-01-01T00:00:05Z"), false, true, 0),
          events.get(events.size() - 1));
      assertArrayEquals(new String[] {"B"}, (String[]) value("warning/property/ActiveCodes"));
      assertEquals("Fault", value("warning/property/State"));

      graph.apply(
          streams(
              """
        <Condition><Unavailable at sequence="3" dataItemId="warning"/></Condition>
        """),
          false);
      assertEquals(
          new Event(
              second,
              "",
              Instant.parse("2025-01-01T00:00:01Z"),
              false,
              false,
              StatusCodes.Bad_NotConnected),
          events.get(events.size() - 1));

      graph.apply(
          streams(
              """
        <Condition><Fault at sequence="4" dataItemId="warning" nativeCode="A">Again</Fault></Condition>
        """),
          false);
      graph.disconnected();
      var lost = events.get(events.size() - 1);
      assertEquals(first, lost.id());
      assertEquals(StatusCodes.Bad_NoCommunication, lost.quality());
      assertFalse(lost.retained());

      graph.apply(
          streams(
              """
        <Condition><Warning at sequence="5" dataItemId="warning" nativeCode="A">Model</Warning></Condition>
        """),
          true);
      var replacement = build(PROBE);
      replacement.install(graph);
      graph = replacement;
      var removed = events.get(events.size() - 1);
      assertEquals(first, removed.id());
      assertEquals(StatusCodes.Bad_NodeIdUnknown, removed.quality());
      assertFalse(removed.retained());
    } finally {
      server.getEventNotifier().unregister(listener);
    }
  }

  @Test
  void instanceChildrenMatchPublishedDeclarationsIncludingInheritedRules() {
    int checked = 0;
    for (var instance : space.getNodeManager().getNodes()) {
      for (var reference : forward(instance.getNodeId(), NodeIds.HasTypeDefinition)) {
        checked += checkDeclarations(instance, target(reference));
      }
    }
    assertTrue(checked > 50, "Expected a representative set of properties, checked " + checked);
  }

  private int checkDeclarations(UaNode instance, NodeId type) {
    if (!type.getNamespaceIndex().equals(namespace.getNamespaceIndex())) {
      return 0;
    }
    var manager = namespace.getNodeManager();
    int count = 0;
    for (var ref : manager.getReferences(type)) {
      if (!ref.isForward() && ref.getReferenceTypeId().equals(NodeIds.HasSubtype)) {
        count += checkDeclarations(instance, target(ref));
        continue;
      }

      if (!ref.isForward()
          || !List.of(NodeIds.HasProperty, NodeIds.HasComponent, NodeIds.Organizes)
              .contains(ref.getReferenceTypeId())) {
        continue;
      }
      var declaration = manager.getNode(target(ref)).orElseThrow();
      var matches =
          forward(instance.getNodeId(), ref.getReferenceTypeId()).stream()
              .map(this::target)
              .map(id -> space.getNodeManager().getNode(id).orElseThrow())
              .filter(child -> child.getBrowseName().equals(declaration.getBrowseName()))
              .toList();
      String path = instance.getNodeId() + " / " + declaration.getBrowseName();
      boolean mandatory =
          manager.getReferences(declaration.getNodeId()).stream()
              .anyMatch(
                  rule ->
                      rule.isForward()
                          && rule.getReferenceTypeId().equals(NodeIds.HasModellingRule)
                          && target(rule).equals(NodeIds.ModellingRule_Mandatory));
      if (mandatory || !matches.isEmpty()) {
        assertEquals(1, matches.size(), path);
        assertEquals(declaration.getNodeClass(), matches.get(0).getNodeClass(), path);
        if (declaration instanceof UaVariableNode expected) {
          var actual = assertInstanceOf(UaVariableNode.class, matches.get(0), path);
          assertEquals(expected.getDataType(), actual.getDataType(), path);
          assertEquals(expected.getValueRank(), actual.getValueRank(), path);
        }
        count++;
      }
    }
    return count;
  }

  private NodeId target(Reference reference) {
    return reference.getTargetNodeId().toNodeId(server.getNamespaceTable()).orElseThrow();
  }

  private List<Reference> forward(NodeId source, NodeId type) {
    return space.getNodeManager().getReferences(source).stream()
        .filter(r -> r.isForward() && r.getReferenceTypeId().equals(type))
        .toList();
  }

  @Test
  void resolvesMissingAssetTypeAndRejectsPartialInventories() throws IOException {
    var inventory = new AssetInventory(new Nodes(space, model), "agent/test");
    try {
      graph.apply(
          streams(
              """
        <Events><AssetChanged at sequence="1" dataItemId="asset">tool-1</AssetChanged></Events>
        """),
          true);
      assertTrue(variable("asset").getValue().statusCode().isUncertain());

      String xml =
          """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.0">
          <Header instanceId="1" assetCount="1"/>
          <Assets><CuttingTool assetId="tool-1" timestamp="2025-01-01T00:00:02Z"/></Assets>
        </MTConnectAssets>
        """;
      inventory.update((Assets) MtConnectXml.parse(input(xml)));
      graph.resolveAssetTypes(inventory);
      assertTrue(variable("asset").getValue().statusCode().isGood());
      assertEquals(
          new DateTime(Instant.parse("2025-01-01T00:00:01Z")),
          variable("asset").getValue().sourceTime());
      assertEquals("CuttingTool", ((AssetEventDataType) value("asset")).getAssetType());

      var truncated =
          (Assets)
              MtConnectXml.parse(
                  input(
                      xml.replace("tool-1", "tool-2").replace("assetCount=\"1", "assetCount=\"2")));
      assertThrows(IllegalArgumentException.class, () -> inventory.update(truncated));
      assertEquals("CuttingTool", inventory.typeOf("tool-1"));
      assertNull(inventory.typeOf("tool-2"));
      inventory.disconnected();
      assertNull(inventory.typeOf("tool-1"));
    } finally {
      inventory.clear();
    }
  }

  @Test
  void aSingleConstrainedStateIsAnExplicitSubstituteWhenMissing() throws IOException {
    graph.apply(streams("<Events/>"), true);
    assertEquals(uint(2), value("mode"));
    assertEquals("SPINDLE", value("mode/property/ValueAsText"));
    assertEquals(
        StatusCodes.Uncertain_SubstituteValue, variable("mode").getValue().statusCode().value());
    assertNull(variable("mode").getValue().sourceTime());

    graph.apply(
        streams(
            """
      <Events><RotaryMode at dataItemId="mode" sequence="2">SPINDLE</RotaryMode></Events>
      """),
        false);
    assertTrue(variable("mode").getValue().statusCode().isGood());
    graph.disconnected();
    assertEquals(
        StatusCodes.Uncertain_SubstituteValue, variable("mode").getValue().statusCode().value());
  }

  @Test
  void boundsNodeIdsForLongConditionTextWithoutCollidingWithLiteralKeys() {
    String source = "Long alarm message ".repeat(400);
    String encoded = Nodes.segment(source);
    assertEquals(encoded, Nodes.segment(source));
    assertTrue(encoded.length() < 100);
    assertNotEquals(encoded, Nodes.segment(encoded));
    assertNotEquals(encoded, Nodes.segment(source + "!"));
  }

  @Test
  void tracksNativeQualityDurationAndRecovery() throws IOException {
    graph.apply(
        streams(
            """
      <Samples>
        <Temperature at dataItemId="temp" sequence="1" quality="INVALID">20</Temperature>
        <AmperageTimeSeries at dataItemId="series" sampleCount="1" duration="0.25" sequence="2">3</AmperageTimeSeries>
      </Samples>
      """),
        true);
    assertEquals(StatusCodes.Bad_SensorFailure, variable("temp").getValue().statusCode().value());
    assertEquals(250d, value("series/property/Duration"));
    graph.apply(
        streams(
            """
      <Samples><Temperature at dataItemId="temp" sequence="3" quality="UNVERIFIABLE">21</Temperature></Samples>
      """),
        false);
    assertTrue(variable("temp").getValue().statusCode().isUncertain());
    graph.apply(
        streams(
            """
      <Events><Temperature at dataItemId="temp" sequence="4">22</Temperature></Events>
      """),
        false);
    assertEquals(StatusCodes.Bad_TypeMismatch, variable("temp").getValue().statusCode().value());
    graph.apply(
        streams(
            """
      <Samples><Temperature at dataItemId="temp" sequence="5" quality="VALID">23</Temperature></Samples>
      """),
        false);
    assertTrue(variable("temp").getValue().statusCode().isGood());
    assertEquals(23d, value("temp"));
  }

  @Test
  void installsHasTypeDefinitionForwardOnlyWithoutInverseReferencesOnTypes() {
    assertTrue(space.getNodeManager().getReferences(NodeIds.PropertyType).isEmpty());
    assertTrue(space.getNodeManager().getReferences(model.id("MTSampleType")).isEmpty());
    assertTrue(space.getNodeManager().getReferences(model.id("MTDeviceType")).isEmpty());

    reference("item/temp", NodeIds.HasTypeDefinition, model.id("MTSampleType"));
    reference("item/temp/property/Category", NodeIds.HasTypeDefinition, NodeIds.PropertyType);
    reference("component/x", NodeIds.HasTypeDefinition, model.id("LinearType"));
    assertEquals(model.id("MTSampleType"), variable("temp").getTypeDefinitionNode().getNodeId());
    assertEquals(
        NodeIds.PropertyType,
        variable("temp/property/Category").getTypeDefinitionNode().getNodeId());
  }

  @Test
  void cachesDataSetEntryXmlAcrossDeltasRemovalsAndUnavailableClears() throws IOException {
    graph.apply(
        streams(
            """
            <Events><VariableDataSet at sequence="1" dataItemId="dataset">
              <Entry key="A">10</Entry><Entry key="B">20</Entry><Entry key="C">30</Entry>
            </VariableDataSet></Events>
            """),
        true);
    assertEquals(
        "<Entries>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"A\">10</Entry>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"B\">20</Entry>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"C\">30</Entry>"
            + "</Entries>",
        value("dataset"));

    graph.apply(
        streams(
            """
            <Events><VariableDataSet at sequence="2" dataItemId="dataset">
              <Entry key="B">25</Entry>
            </VariableDataSet></Events>
            """),
        false);
    assertEquals(
        "<Entries>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"A\">10</Entry>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"B\">25</Entry>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"C\">30</Entry>"
            + "</Entries>",
        value("dataset"));

    graph.apply(
        streams(
            """
            <Events><VariableDataSet at sequence="3" dataItemId="dataset">
              <Entry key="A" removed="true"/>
            </VariableDataSet></Events>
            """),
        false);
    assertEquals(
        "<Entries>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"B\">25</Entry>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"C\">30</Entry>"
            + "</Entries>",
        value("dataset"));

    graph.apply(
        streams(
            """
            <Events><VariableDataSet at sequence="4" dataItemId="dataset">UNAVAILABLE</VariableDataSet></Events>
            """),
        false);
    assertEquals(StatusCodes.Bad_NotConnected, variable("dataset").getValue().statusCode().value());
    assertNull(value("dataset"));

    graph.apply(
        streams(
            """
            <Events><VariableDataSet at sequence="5" dataItemId="dataset">
              <Entry key="A">100</Entry>
            </VariableDataSet></Events>
            """),
        false);
    assertEquals(
        "<Entries>"
            + "<Entry xmlns=\"urn:mtconnect.org:MTConnectStreams:2.5\" key=\"A\">100</Entry>"
            + "</Entries>",
        value("dataset"));
  }

  @Test
  void timeSeriesUsesFinalPointFastPathAndExpandsForZeroIntervalOrExternalObservers()
      throws IOException {
    var series = variable("series");
    assertFalse(Nodes.hasExternalObservers(series));

    // Fast path: no zero-interval monitored item and no external observer.
    graph.apply(
        streams(
            """
            <Samples><AmperageTimeSeries at dataItemId="series" sequence="1" sampleCount="4">
              10 20 30 40
            </AmperageTimeSeries></Samples>
            """),
        false);
    assertEquals(40.0, series.getValue().value().value());
    assertEquals(
        new DateTime(Instant.parse("2025-01-01T00:00:01Z")), series.getValue().sourceTime());
    assertEquals(4.0, value("series/property/SampleRate"));

    // Validation still runs on the fast path.
    graph.apply(
        streams(
            """
            <Samples><AmperageTimeSeries at dataItemId="series" sequence="2" sampleCount="4">
              10 20
            </AmperageTimeSeries></Samples>
            """),
        false);
    assertEquals(StatusCodes.Bad_DecodingError, series.getValue().statusCode().value());

    // Zero-interval monitored item triggers full chronological expansion.
    var samples = new LinkedBlockingQueue<DataValue>();
    var item = MtConnectBindingTest.item(server, series.getNodeId(), 0, samples);
    space.onDataItemsCreated(List.of(item));
    try {
      samples.clear();
      graph.apply(
          streams(
              """
              <Samples><AmperageTimeSeries at dataItemId="series" sequence="3" sampleCount="3">
                1 2 4
              </AmperageTimeSeries></Samples>
              """),
          false);
      assertEquals(3, samples.size());
      assertEquals(1.0, samples.remove().value().value());
      assertEquals(2.0, samples.remove().value().value());
      assertEquals(4.0, samples.remove().value().value());
    } finally {
      space.onDataItemsDeleted(List.of(item));
    }
    assertFalse(space.hasZeroIntervalItems(series.getNodeId()));

    // External observer triggers full expansion until removed.
    var observed = new ArrayList<Double>();
    AttributeObserver observer =
        (node, id, value) -> {
          if (id == AttributeId.Value) {
            observed.add((Double) ((DataValue) value).value().value());
          }
        };
    AttributeObserver unrelated = (node, id, value) -> {};
    series.addAttributeObserver(observer);
    assertTrue(Nodes.hasExternalObservers(series));
    series.removeAttributeObserver(unrelated);
    assertTrue(Nodes.hasExternalObservers(series));
    graph.apply(
        streams(
            """
            <Samples><AmperageTimeSeries at dataItemId="series" sequence="4" sampleCount="3">
              5 6 7
            </AmperageTimeSeries></Samples>
            """),
        false);
    assertEquals(List.of(5.0, 6.0, 7.0), observed);
    series.removeAttributeObserver(observer);
    assertFalse(Nodes.hasExternalObservers(series));
  }

  @Test
  void applyReportsAssetObservationsEvenWhenUnmapped() throws IOException {
    assertFalse(
        graph.apply(
            streams(
                """
                <Samples><Temperature at dataItemId="temp" sequence="1">20</Temperature></Samples>
                """),
            false));
    assertTrue(
        graph.apply(
            streams(
                """
                <Events><AssetChanged at dataItemId="unknown" sequence="2">tool-9</AssetChanged></Events>
                """),
            false));
  }
}
