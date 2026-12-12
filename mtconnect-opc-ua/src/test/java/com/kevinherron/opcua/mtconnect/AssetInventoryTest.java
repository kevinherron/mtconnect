package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.Asset;
import com.kevinherron.mtconnect.Assets;
import com.kevinherron.mtconnect.MtConnectXml;
import com.kevinherron.mtconnect.XmlElement;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AssetInventoryTest {
  private static final String TIME = "2026-01-02T03:04:05.123456Z";
  private static final String ROOT = "agent/test/asset/";
  private static final String LIFE = "01/LifeCycle/";
  private static final String ITEM = LIFE + "CuttingItems/CuttingItem/01/";
  private static final String TOOL =
      """
      <CuttingTool assetId="01" at deviceUuid="d" hash="abc" toolId="0001" serialNumber="007">
        <CuttingToolArchetypeReference>catalog</CuttingToolArchetypeReference>
        <CuttingToolLifeCycle>
          <CutterStatus><Status>USED</Status><Status>AVAILABLE</Status></CutterStatus>
          <ReconditionCount maximumCount="4">1</ReconditionCount>
          <ToolLife type="PART_COUNT" countDirection="UP">23</ToolLife>
          <ToolLife type="MINUTES" countDirection="DOWN" initial="100" limit="3">86</ToolLife>
          <ProgramToolNumber>002</ProgramToolNumber>
          <Location type="POT" negativeOverlap="1" toolRack="004">09</Location>
          <ProcessSpindleSpeed minimum="5" maximum="75" nominal="50"/>
          <ProcessFeedRate nominal="5">4.5</ProcessFeedRate>
          <Measurements><Weight>130</Weight><PointAngle>90</PointAngle></Measurements>
          <CuttingItems count="2">%s%s</CuttingItems>
        </CuttingToolLifeCycle>
      </CuttingTool>
      """;
  private static final String FIRST =
      """
      <CuttingItem indices="01" itemId="A" manufacturers="Acme, XYZ" grade="G">
        <Description>FACE MILL</Description><Locus>FLUTE:1</Locus>
        <CutterStatus><Status>NEW</Status></CutterStatus>
        <ItemLife type="MINUTES" countDirection="UP" initial="0" warning="80">159</ItemLife>
        <ItemLife type="WEAR">0.1</ItemLife>
        <Measurements>
          <CuttingDiameter nominal="50.8" minimum="45" maximum="55" significantDigits="5"
              nativeUnits="INCH">50.038</CuttingDiameter>
          <FunctionalLength code="LF1">149.0741</FunctionalLength>
          <FunctionalLength code="LF2">13</FunctionalLength>
        </Measurements>
      </CuttingItem>
      """;
  private static final String SECOND =
      """
      <CuttingItem indices="2-4,6"><ItemLife type="MINUTES">8</ItemLife></CuttingItem>
      """;
  private static final String ARCHETYPE =
      """
      <CuttingToolArchetype assetId="catalog" at toolId="0001">
        <CuttingToolDefinition format="TEXT">spec</CuttingToolDefinition>
        <CuttingToolLifeCycle>
          <CuttingToolLife type="MINUTES" limit="0" initial="30"/>
          <Measurements><BodyDiameterMax nominal="5"/></Measurements>
        </CuttingToolLifeCycle>
      </CuttingToolArchetype>
      """;

  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
  private Nodes agent;
  private AssetInventory inventory;
  private Set<NodeId> baseline;
  private int references;

  @BeforeAll
  void start(@TempDir Path dir) {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(new FileBasedCertificateQuarantine(dir.toFile())))
            .build();
    server = new OpcUaServer(config, profile -> null);
    server.getNamespaceTable().add("urn:unrelated");
    namespace = MtConnectNamespace.create(server);
    namespace.startup();
    space = new InstanceSpace(server);
    space.startup();
    server.getEventFactory().startup();
    agent = new Nodes(space, new CompanionModel(space, namespace));
    agent.folder(NodeIds.ObjectsFolder, "agent/test/assets", agent.local("Assets"));
    agent.object("agent/test/device/d", agent.local("d"), agent.model.id("MTDeviceType"), false);
    agent.install(null);
    inventory = new AssetInventory(agent, "agent/test");
    baseline = Set.copyOf(agent.getNodeManager().getNodeIds());
    references = referenceCount();
  }

  private int referenceCount() {
    return agent.getNodeManager().getReferenceMap().values().stream().mapToInt(r -> r.size()).sum();
  }

  @AfterEach
  void clear() {
    inventory.clear();
    assertEquals(baseline, Set.copyOf(agent.getNodeManager().getNodeIds()));
    assertEquals(references, referenceCount());
    assertTrue(space.dataItems().isEmpty());
  }

  @AfterAll
  void close() {
    space.shutdown();
    namespace.shutdown();
    server.shutdown().join();
  }

  private static Assets assets(String content) throws IOException {
    var xml =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7"
            xmlns:a="urn:a" xmlns:b="urn:b" xmlns:xlink="http://www.w3.org/1999/xlink">
          <Header instanceId="1"/><Assets>%s</Assets>
        </MTConnectAssets>
        """
            .formatted(content.replace(" at", " timestamp=\"" + TIME + "\""));
    return (Assets)
        MtConnectXml.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private UaNode node(String path) {
    return agent
        .getNodeManager()
        .getNode(agent.id(ROOT + path))
        .orElseThrow(() -> new AssertionError(path));
  }

  private UaVariableNode variable(String path) {
    return assertInstanceOf(UaVariableNode.class, node(path));
  }

  private Object value(String path) {
    var v = variable(path);
    assertEquals(1, v.getAccessLevel().intValue());
    assertEquals(1, v.getUserAccessLevel().intValue());
    assertTrue(v.getValue().statusCode().isGood(), path);
    return v.getValue().value().value();
  }

  private void status(String path, long code) {
    DataValue value = variable(path).getValue();
    assertEquals(code, value.statusCode().value(), path);
    assertNull(value.value().value());
  }

  private void absent(String path) {
    var id = agent.id(ROOT + path);
    assertFalse(agent.getNodeManager().containsNode(id), path);
    assertTrue(agent.getNodeManager().getReferences(id).isEmpty(), path);
  }

  private void link(NodeId from, NodeId type, NodeId to) {
    var expected = new Reference(from, type, to.expanded(), true);
    assertEquals(
        1,
        agent.getNodeManager().getReferences(from).stream().filter(expected::equals).count(),
        expected.toString());
  }

  private void type(String path, String name) {
    link(node(path).getNodeId(), NodeIds.HasTypeDefinition, agent.id("type/MT" + name + "Type"));
  }

  private String units(String path) {
    String property = path + "/property/EngineeringUnits";
    assertEquals(new QualifiedName(0, "EngineeringUnits"), node(property).getBrowseName());
    return ((EUInformation) value(property)).getDisplayName().getText();
  }

  @Test
  void publishesDiscoverableTypesDeclarationsAndRules() {
    var base = agent.id("type/MTAssetType");
    link(NodeIds.BaseObjectType, NodeIds.HasSubtype, base);
    link(base, NodeIds.HasSubtype, agent.id("type/MTCuttingToolType"));
    link(NodeIds.BaseAnalogType, NodeIds.HasSubtype, agent.id("type/MTToolLifeType"));
    link(NodeIds.BaseAnalogType, NodeIds.HasSubtype, agent.id("type/MTMeasurementType"));
    link(
        agent.id("type/MTAssetType/property/Xml"),
        NodeIds.HasModellingRule,
        NodeIds.ModellingRule_Mandatory);
    link(
        agent.id("type/MTToolLifeType/property/Limit"),
        NodeIds.HasModellingRule,
        NodeIds.ModellingRule_Optional);
    link(
        agent.id("type/MTCuttingToolLifeCycleType/ToolLife"),
        NodeIds.HasModellingRule,
        NodeIds.ModellingRule_OptionalPlaceholder);
    assertTrue(server.getObjectTypeTree().containsType(base));
    assertTrue(server.getVariableTypeTree().containsType(agent.id("type/MTToolLifeType")));
  }

  @Test
  void separatesAssemblyAndItemValuesWithMetadataAndLocalArchetype() throws Exception {
    inventory.update(assets(TOOL.formatted(FIRST, SECOND) + ARCHETYPE));
    type("01", "CuttingTool");
    type("catalog", "CuttingToolArchetype");
    type("01/LifeCycle", "CuttingToolLifeCycle");
    type(ITEM.substring(0, ITEM.length() - 1), "CuttingItem");
    type(ITEM + "ItemLife/MINUTES", "ToolLife");
    assertEquals("0001", value("01/property/ToolId"));
    assertEquals("007", value("01/property/SerialNumber"));
    assertEquals("abc", value("01/property/Hash"));
    assertEquals(new DateTime(Instant.parse(TIME)), value("01/property/Timestamp"));
    link(agent.id("agent/test/device/d"), agent.model.id("HasMTReference"), node("01").getNodeId());
    link(node("01").getNodeId(), agent.model.id("HasMTReference"), node("catalog").getNodeId());
    assertArrayEquals(new String[] {"USED", "AVAILABLE"}, (String[]) value(LIFE + "CutterStatus"));
    assertEquals(1, variable(LIFE + "CutterStatus").getValueRank());
    assertEquals(uint(1), value(LIFE + "ReconditionCount"));
    assertEquals(uint(4), value(LIFE + "ReconditionCount/property/MaximumCount"));
    assertEquals("002", value(LIFE + "ProgramToolNumber"));
    assertEquals("09", value(LIFE + "Location"));
    assertEquals("004", value(LIFE + "Location/property/ToolRack"));
    assertEquals(1, value(LIFE + "Location/property/NegativeOverlap"));
    assertEquals(23d, value(LIFE + "ToolLife/PART_COUNT"));
    assertEquals(86d, value(LIFE + "ToolLife/MINUTES"));
    assertEquals(3d, value(LIFE + "ToolLife/MINUTES/property/Limit"));
    assertEquals("min", units(LIFE + "ToolLife/MINUTES"));
    assertEquals("mm/s", units(LIFE + "ProcessFeedRate"));
    assertEquals("r/min", units(LIFE + "ProcessSpindleSpeed"));
    status(LIFE + "ProcessSpindleSpeed", StatusCodes.Bad_NoData);
    assertEquals("g", units(LIFE + "Measurements/Weight"));
    assertEquals("°", units(LIFE + "Measurements/PointAngle"));
    assertEquals("FACE MILL", value(ITEM + "Description"));
    assertArrayEquals(
        new String[] {"Acme", "XYZ"}, (String[]) value(ITEM + "property/Manufacturers"));
    assertEquals(159d, value(ITEM + "ItemLife/MINUTES"));
    assertEquals(80d, value(ITEM + "ItemLife/MINUTES/property/Warning"));
    assertEquals("mm", units(ITEM + "ItemLife/WEAR"));
    assertEquals(8d, value(LIFE + "CuttingItems/CuttingItem/2-4%2C6/ItemLife/MINUTES"));
    var diameter = ITEM + "Measurements/CuttingDiameter";
    type(diameter, "Measurement");
    assertEquals(50.038, value(diameter));
    assertEquals("mm", units(diameter));
    assertEquals("INCH", value(diameter + "/property/NativeUnits"));
    assertEquals(5, value(diameter + "/property/SignificantDigits"));
    assertEquals(50.8, value(diameter + "/property/Nominal"));
    assertEquals(new Range(45d, 55d), value(diameter + "/property/EURange"));
    assertEquals("TEXT", value("catalog/CuttingToolDefinition/property/Format"));
    status("catalog/LifeCycle/CuttingToolLife/MINUTES", StatusCodes.Bad_NoData);
    assertEquals(5d, value("catalog/LifeCycle/Measurements/BodyDiameterMax/property/Nominal"));
  }

  @Test
  void reusesVariablesAcrossReordersAndRemovesObsoleteFieldsAndLinks() throws Exception {
    String original = TOOL.formatted(FIRST, SECOND);
    inventory.update(assets(original + ARCHETYPE));
    var counter = variable(ITEM + "ItemLife/MINUTES");
    var length = variable(ITEM + "Measurements/FunctionalLength/LF1");
    var minutes = variable(LIFE + "ToolLife/MINUTES");
    String reordered =
        TOOL.formatted(
                SECOND,
                FIRST
                    .replace("159", "101")
                    .replace("LF1", "X")
                    .replace("LF2", "LF1")
                    .replace("\"X\"", "\"LF2\"")
                    .replace(" warning=\"80\"", ""))
            .replace("86</", "72</")
            .replace("hash=\"abc\"", "station=\"A\"");
    inventory.update(assets(reordered));
    assertSame(counter, variable(ITEM + "ItemLife/MINUTES"));
    assertSame(length, variable(ITEM + "Measurements/FunctionalLength/LF1"));
    assertSame(minutes, variable(LIFE + "ToolLife/MINUTES"));
    assertEquals(13d, length.getValue().value().value());
    assertEquals(101d, counter.getValue().value().value());
    assertEquals(72d, minutes.getValue().value().value());
    absent(ITEM + "ItemLife/MINUTES/property/Warning");
    absent("01/property/Hash");
    absent("catalog");
    assertEquals("A", value("01/property/Station"));
    inventory.update(assets(ARCHETYPE + reordered));
    link(node("01").getNodeId(), agent.model.id("HasMTReference"), node("catalog").getNodeId());
    inventory.update(
        assets(
            reordered.replace(
                    "<CuttingToolArchetypeReference>",
                    "<CuttingToolArchetypeReference source=\"https://example.org/\">")
                + ARCHETYPE));
    assertTrue(
        agent.getNodeManager().getReferences(node("01").getNodeId()).stream()
            .noneMatch(
                r ->
                    r.isForward()
                        && r.getReferenceTypeId().equals(agent.model.id("HasMTReference"))));
    inventory.update(assets("<File assetId=\"01\" at size=\"5\"/>"));
    type("01", "File");
    absent(LIFE + "ToolLife/MINUTES");
    absent(ITEM + "ItemLife/MINUTES");
    assertEquals("File", value("01/property/AssetType"));
    assertEquals(ulong(5), value("01/property/Size"));
  }

  @Test
  void handlesMalformedFieldsRecoveryAndDuplicateInventoriesIndependently() throws Exception {
    String content =
        TOOL.formatted(FIRST, SECOND)
                .replace("159", "Inf")
                .replace("initial=\"100\"", "initial=\"bad\"")
                .replace("minimum=\"45\"", "minimum=\"9x\"")
            + "<RawMaterial assetId=\"r\" at><HasMaterial>maybe</HasMaterial><CurrentQuantity>1</CurrentQuantity></RawMaterial>";
    inventory.update(assets(content));
    status(ITEM + "ItemLife/MINUTES", StatusCodes.Bad_DecodingError);
    status(LIFE + "ToolLife/MINUTES/property/Initial", StatusCodes.Bad_DecodingError);
    status(ITEM + "Measurements/CuttingDiameter/property/Minimum", StatusCodes.Bad_DecodingError);
    status("r/HasMaterial", StatusCodes.Bad_DecodingError);
    absent(ITEM + "Measurements/CuttingDiameter/property/EURange");
    assertEquals(uint(1), value("r/CurrentQuantity"));
    assertTrue(value("01/property/Xml").toString().contains("Inf"));
    var life = variable(LIFE + "ToolLife/MINUTES");
    assertThrows(
        IllegalArgumentException.class,
        () -> inventory.update(assets(TOOL.formatted("", "") + content)));
    assertEquals(86d, value(LIFE + "ToolLife/MINUTES"));
    inventory.disconnected();
    status(LIFE + "ToolLife/MINUTES", StatusCodes.Bad_NoCommunication);
    status("r/CurrentQuantity", StatusCodes.Bad_NoCommunication);
    inventory.update(assets(content));
    assertSame(life, variable(LIFE + "ToolLife/MINUTES"));
    assertEquals(0L, life.getValue().statusCode().value());
    assertEquals(new DateTime(Instant.parse(TIME)), life.getValue().sourceTime());
    status(ITEM + "ItemLife/MINUTES", StatusCodes.Bad_DecodingError);
    inventory.update(assets(content.replace("nativeUnits=\"INCH\"", "units=\"INCH\"")));
    var diameter = ITEM + "Measurements/CuttingDiameter";
    assertEquals("INCH", units(diameter));
    assertEquals(1L << 14, variable(diameter).getValue().statusCode().value());
  }

  @Test
  void modelsDocumentsAndMaterialWithoutParsingOpaquePayloads() throws Exception {
    inventory.update(
        assets(
            """
      <RawMaterial assetId="r" at name="spool" containerType="ROLL">
        <Form>FILAMENT</Form><HasMaterial>1</HasMaterial><InitialDimension>1 2 3</InitialDimension>
        <CurrentVolume>5.2</CurrentVolume><LastUseDate>bad</LastUseDate>
        <Material id="03" type="PLA"><Lot>007</Lot><ManufacturingDate>2026-01-01</ManufacturingDate></Material>
      </RawMaterial>
      <File assetId="f" at name="test.nc" versionId="02" size="8000000000" state="PRODUCTION">
        <FileProperties><FileProperty name="Mode">007</FileProperty></FileProperties>
        <FileLocation href="file:///file" xlink:type="locator"/>
        <CreationTime>2026-01-02T03:04:05.123456Z</CreationTime>
        <Destinations><Destination>abc</Destination><Destination>def</Destination></Destinations>
      </File>
      <FileArchetype assetId="fa" at mediaType="text/plain" applicationCategory="INSTRUCTIONS">
        <FileComments><FileComment timestamp="2026-01-01T00:00:00Z">Question</FileComment></FileComments>
      </FileArchetype>
      <QIFDocumentWrapper assetId="q" at qifDocumentType="RESULTS">
        <QIFDocument><a:Report id="007"><b:Count>012</b:Count></a:Report></QIFDocument>
      </QIFDocumentWrapper>
      """));
    type("r", "RawMaterial");
    assertEquals(true, value("r/HasMaterial"));
    assertEquals("007", value("r/Material/Lot"));
    assertEquals(
        new DateTime(Instant.parse("2026-01-01T00:00:00Z")), value("r/Material/ManufacturingDate"));
    status("r/LastUseDate", StatusCodes.Bad_DecodingError);
    assertArrayEquals(new Double[] {1d, 2d, 3d}, (Double[]) value("r/InitialDimension"));
    assertEquals("mm³", units("r/CurrentVolume"));
    type("f", "File");
    assertEquals(ulong(8000000000L), value("f/property/Size"));
    assertEquals("007", value("f/FileProperties/FileProperty/Mode"));
    assertEquals("file:///file", value("f/FileLocation/property/Href"));
    assertEquals(
        "locator", value("f/FileLocation/attribute/http%3A%2F%2Fwww.w3.org%2F1999%2Fxlink/type"));
    assertEquals("def", value("f/Destinations/Destination/#2"));
    assertEquals(new DateTime(Instant.parse(TIME)), value("f/CreationTime"));
    type("fa", "FileArchetype");
    assertEquals("text/plain", value("fa/property/MediaType"));
    var comment = "fa/FileComments/FileComment/2026-01-01T00%3A00%3A00Z";
    assertEquals("Question", value(comment));
    assertEquals(NodeIds.DateTime, variable(comment + "/property/Timestamp").getDataType());
    type("q", "QIFDocumentWrapper");
    assertEquals("RESULTS", value("q/property/QifDocumentType"));
    assertEquals("012", value("q/QIFDocument/element/urn%3Aa/Report/007/element/urn%3Ab/Count"));
  }

  @Test
  void modelsProductionAssetsAndConfiguration() throws Exception {
    inventory.update(
        assets(
            """
      <ComponentConfigurationParameters assetId="c" at><ParameterSets><ParameterSet name="P">
        <Parameters><Parameter identifier="x" name="mode">
          <Minimum>0</Minimum><Value>001</Value></Parameter></Parameters>
        <Parameter identifier="y" minimum="3">002</Parameter>
      </ParameterSet></ParameterSets></ComponentConfigurationParameters>
      <Fixture assetId="f" at><CalibrationDate>2026-01-01T00:00:00Z</CalibrationDate>
        <Measurements><Weight units="KILOGRAM">50.5</Weight></Measurements></Fixture>
      <Pallet assetId="p" at><PalletNumber>17</PalletNumber></Pallet>
      <Part assetId="piece" at><PartIdentifiers><UniqueIdentifier type="SERIAL_NUMBER" at>003</UniqueIdentifier></PartIdentifiers></Part>
      <PartArchetype assetId="pa" at><Customers><Customer customerId="04" name="ACME"/></Customers></PartArchetype>
      <Process assetId="pr" at><Routing routingId="p"><ProcessStep stepId="1" sequence="4" optional="true">
        <Duration>54.9</Duration></ProcessStep></Routing></Process>
      <ProcessArchetype assetId="pra" at><Routings><Routing routingId="P" precedence="2"/></Routings></ProcessArchetype>
      <Task assetId="t" at><TaskState>ACTIVE</TaskState><SubTasks><Task assetId="09" at>
        <TaskType>LOAD</TaskType></Task></SubTasks></Task>
      <TaskArchetype assetId="ta" at><Priority>3</Priority><SubTaskRefs>
        <SubTaskRef order="2" parallel="false">B</SubTaskRef></SubTaskRefs></TaskArchetype>
      """));
    type("c", "ComponentConfigurationParameters");
    String set = "c/ParameterSets/ParameterSet/P/";
    assertEquals("001", value(set + "Parameters/Parameter/x/Value"));
    assertEquals(0d, value(set + "Parameters/Parameter/x/Minimum"));
    assertEquals(3d, value(set + "Parameter/y/property/MinimumAttribute"));
    assertEquals("002", value(set + "Parameter/y/Value"));
    type("f", "Fixture");
    assertEquals("kg", units("f/Measurements/Weight"));
    type("p", "Pallet");
    assertEquals(17, value("p/PalletNumber"));
    type("piece", "Part");
    assertEquals("003", value("piece/PartIdentifiers/UniqueIdentifier/SERIAL_NUMBER"));
    type("pa", "PartArchetype");
    assertEquals("ACME", value("pa/Customers/Customer/04/property/Name"));
    type("pr", "Process");
    assertEquals(true, value("pr/Routing/ProcessStep/1/property/Optional"));
    assertEquals(54.9, value("pr/Routing/ProcessStep/1/Duration"));
    type("pra", "ProcessArchetype");
    assertEquals(2, value("pra/Routings/Routing/P/property/Precedence"));
    type("t", "Task");
    assertEquals("LOAD", value("t/SubTasks/Task/09/TaskType"));
    type("ta", "TaskArchetype");
    assertEquals(3, value("ta/Priority"));
    assertEquals(false, value("ta/SubTaskRefs/SubTaskRef/2/property/Parallel"));
  }

  @Test
  void keepsGenericNamesDistinctIncludingExtensionsInsideCountersAndMixedContent()
      throws Exception {
    inventory.update(
        assets(
            """
      <a:CuttingTool assetId="v" at>
        <a:Meta a:id="01" b:id="02">before<a:Value>0002</a:Value>and<a:Value/>after</a:Meta>
        <CurrentVolume>002.50</CurrentVolume><CurrentVolume xmlns="">03</CurrentVolume>
      </a:CuttingTool>
      <CuttingTool assetId="t" at><CuttingToolLifeCycle>
        <CutterStatus><Status>USED</Status><a:Status>unexpected</a:Status></CutterStatus>
        <ToolLife type="MINUTES" a:warning="009">3<b:Memo key="x/y">abc</b:Memo></ToolLife>
        <Measurements><CuttingDiameter>45</CuttingDiameter><a:CuttingDiameter>002</a:CuttingDiameter></Measurements>
      </CuttingToolLifeCycle></CuttingTool>
      """));
    type("v", "Asset");
    var a = server.getNamespaceTable().getIndex("urn:a");
    assertEquals(a, node("v").getBrowseName().getNamespaceIndex());
    String meta = "v/element/urn%3Aa/Meta";
    assertEquals("beforeandafter", value(meta + "/#text"));
    assertEquals("01", value(meta + "/attribute/urn%3Aa/id"));
    assertEquals("02", value(meta + "/attribute/urn%3Ab/id"));
    assertEquals("0002", value(meta + "/element/urn%3Aa/Value"));
    assertEquals("", value(meta + "/element/urn%3Aa/Value/#2"));
    assertEquals("002.50", value("v/element/~native/CurrentVolume"));
    assertNotEquals(
        node("v/element/~native/CurrentVolume").getBrowseName(),
        node("v/element/~none/CurrentVolume").getBrowseName());
    assertEquals("unexpected", value("t/LifeCycle/CutterStatus/element/urn%3Aa/Status"));
    assertEquals("009", value("t/LifeCycle/ToolLife/MINUTES/attribute/urn%3Aa/warning"));
    assertEquals("abc", value("t/LifeCycle/ToolLife/MINUTES/element/urn%3Ab/Memo/x%2Fy"));
    assertEquals(45d, value("t/LifeCycle/Measurements/CuttingDiameter"));
    String vendor = "t/LifeCycle/Measurements/element/urn%3Aa/CuttingDiameter";
    assertEquals("002", value(vendor));
    assertEquals(new QualifiedName(a, "CuttingDiameter"), node(vendor).getBrowseName());
  }

  @Test
  void invalidatesAChangedNodeClassAndCleansUpMonitoredItems() throws Exception {
    String source = "<Future assetId=\"x\" at><Reading>%s</Reading></Future>";
    inventory.update(assets(source.formatted("5")));
    String path = "x/element/~native/Reading";
    var values = new LinkedBlockingQueue<DataValue>();
    var item = MtConnectBindingTest.item(server, node(path).getNodeId(), 0, values);
    space.onDataItemsCreated(List.of(item));
    try {
      assertEquals("5", values.remove().value().value());
      inventory.update(assets(source.formatted("<Nested>42</Nested>")));
      assertTrue(values.remove().statusCode().isBad());
      inventory.update(assets(source.formatted("9")));
      assertEquals("9", values.remove().value().value());
      inventory.clear();
      assertEquals(StatusCodes.Bad_NodeIdUnknown, values.remove().statusCode().value());
    } finally {
      space.onDataItemsDeleted(List.of(item));
    }
    inventory.update(assets(source.formatted("12")));
    assertTrue(values.isEmpty());
  }

  @Test
  void preservesInventoryOnAnAmbiguousFullPageAndReclaimsTheFieldBudget() throws Exception {
    var limited = new AssetInventory(agent, "agent/test", 2);
    String first =
        "<RawMaterial assetId=\"a\" at><Form>BAR</Form><CurrentQuantity>7</CurrentQuantity></RawMaterial>";
    String second = "<RawMaterial assetId=\"b\" at><Form>ROLL</Form></RawMaterial>";
    try {
      limited.update(assets(second + first));
      assertEquals("BAR", value("a/Form"));
      assertEquals(true, value("b/property/StructureTruncated"));
      assertEquals("b", value("b/property/AssetId"));
      assertTrue(value("b/property/Xml").toString().contains("ROLL"));
      absent("b/Form");
      var page = assets(second);
      assertThrows(IllegalArgumentException.class, () -> limited.update(page, 1));
      assertEquals(2, limited.size());
      limited.update(page, 2);
      absent("a");
      assertEquals("ROLL", value("b/Form"));
      absent("b/property/StructureTruncated");
    } finally {
      limited.clear();
    }
  }

  @Test
  void boundsExpandedStatusAndUnitValuesAndKeepsDataItemUnitsUnchanged() throws Exception {
    String large = "X".repeat(65_537);
    String source =
        """
      <CuttingTool assetId="01" at><CuttingToolLifeCycle>
        <CutterStatus><Status>%s</Status><Status>USED</Status></CutterStatus>
        <ToolLife type="MINUTES" units="%s">5</ToolLife>
      </CuttingToolLifeCycle></CuttingTool>
      """
            .formatted(large, large);
    inventory.update(assets(source));
    assertArrayEquals(new String[] {"USED"}, (String[]) value(LIFE + "CutterStatus"));
    assertEquals(5d, value(LIFE + "ToolLife/MINUTES"));
    absent(LIFE + "ToolLife/MINUTES/property/EngineeringUnits");
    assertEquals(true, value("01/property/StructureTruncated"));
    assertTrue(value("01/property/Xml").toString().contains(large));
    for (String unit : List.of("MINUTE", "GRAM", "CUBIC_MILLIMETER")) {
      assertEquals(-1, EngineeringUnits.of(unit).getUnitId());
      assertNotEquals(-1, EngineeringUnits.forAsset(unit).getUnitId());
    }
  }

  @Test
  void boundsUnknownSubtreesAndLongKeysWithoutLosingTheXmlOrOtherAssets() throws Exception {
    var longKey = "X".repeat(600);
    var deep = "<Branch>".repeat(30) + "<Leaf>kept</Leaf>" + "</Branch>".repeat(30);
    var source =
        "<Future assetId=\"x\" at><Name id=\""
            + longKey
            + "\">1</Name>"
            + deep
            + "<Document>"
            + "z".repeat(65537)
            + "</Document></Future>";
    inventory.update(assets(source + ARCHETYPE));
    assertEquals("1", value("x/element/~native/Name/" + Nodes.segment(longKey)));
    assertEquals(true, value("x/property/StructureTruncated"));
    absent("x/element/~native/Document");
    assertTrue(value("x/property/Xml").toString().contains("<Leaf>kept</Leaf>"));
    assertEquals(2, inventory.size());
    type("catalog", "CuttingToolArchetype");
  }

  @Test
  void retainsObjectNodesAcrossUpdatesAndReplacesOnTypeBrowseNameOrNodeClassChange()
      throws Exception {
    String original = TOOL.formatted(FIRST, SECOND);
    inventory.update(assets(original));

    var root = assertInstanceOf(UaObjectNode.class, node("01"));
    var lifeCycle = assertInstanceOf(UaObjectNode.class, node("01/LifeCycle"));
    var measurements = assertInstanceOf(UaObjectNode.class, node(LIFE + "Measurements"));
    var cuttingItems = assertInstanceOf(UaObjectNode.class, node(LIFE + "CuttingItems"));
    var cuttingItem =
        assertInstanceOf(UaObjectNode.class, node(LIFE + "CuttingItems/CuttingItem/01"));
    var toolId = variable("01/property/ToolId");
    var minutes = variable(LIFE + "ToolLife/MINUTES");

    var toolIdWrites = new AtomicInteger();
    toolId.addAttributeObserver(
        (n, attr, v) -> {
          if (attr == AttributeId.Value) {
            toolIdWrites.incrementAndGet();
          }
        });
    var minutesWrites = new AtomicInteger();
    minutes.addAttributeObserver(
        (n, attr, v) -> {
          if (attr == AttributeId.Value) {
            minutesWrites.incrementAndGet();
          }
        });

    // Same timestamp with a changed counter retains every object and skips identical writes.
    inventory.update(assets(original.replace("86</", "72</")));
    assertSame(root, node("01"));
    assertSame(lifeCycle, node("01/LifeCycle"));
    assertSame(measurements, node(LIFE + "Measurements"));
    assertSame(cuttingItems, node(LIFE + "CuttingItems"));
    assertSame(cuttingItem, node(LIFE + "CuttingItems/CuttingItem/01"));
    assertSame(minutes, variable(LIFE + "ToolLife/MINUTES"));
    assertEquals(72d, value(LIFE + "ToolLife/MINUTES"));
    assertEquals(1, minutesWrites.get());
    assertEquals(0, toolIdWrites.get());

    // A new asset timestamp updates sourceTime even on unchanged fields while still retaining
    // objects.
    String laterTime = "2026-01-02T03:05:00Z";
    String laterXml =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7"
            xmlns:a="urn:a" xmlns:b="urn:b" xmlns:xlink="http://www.w3.org/1999/xlink">
          <Header instanceId="1"/><Assets>%s</Assets>
        </MTConnectAssets>
        """
            .formatted(
                original
                    .replace("86</", "72</")
                    .replace(" at", " timestamp=\"" + laterTime + "\""));
    inventory.update(
        (Assets)
            MtConnectXml.parse(
                new ByteArrayInputStream(laterXml.getBytes(StandardCharsets.UTF_8))));
    assertSame(root, node("01"));
    assertSame(lifeCycle, node("01/LifeCycle"));
    assertSame(cuttingItem, node(LIFE + "CuttingItems/CuttingItem/01"));
    assertEquals(1, toolIdWrites.get());
    assertEquals(new DateTime(Instant.parse(laterTime)), toolId.getValue().sourceTime());

    // Replacing CuttingTool with File changes TypeDefinition and BrowseName and replaces the
    // object.
    inventory.update(assets("<File assetId=\"01\" at size=\"5\"/>"));
    var fileRoot = assertInstanceOf(UaObjectNode.class, node("01"));
    assertNotSame(root, fileRoot);
    type("01", "File");

    // Changing only BrowseName with the same TypeDefinition (MTAssetType) still replaces the
    // object.
    inventory.update(assets("<a:Alpha assetId=\"z\" at/>"));
    var alphaRoot = assertInstanceOf(UaObjectNode.class, node("z"));
    inventory.update(assets("<a:Beta assetId=\"z\" at/>"));
    var betaRoot = assertInstanceOf(UaObjectNode.class, node("z"));
    assertNotSame(alphaRoot, betaRoot);
    assertEquals("Beta[z]", betaRoot.getBrowseName().getName());

    // NodeClass transitions Variable -> Object (retained across nested updates) -> Variable.
    String future = "<Future assetId=\"x\" at><Reading>%s</Reading></Future>";
    String readingPath = "x/element/~native/Reading";
    inventory.update(assets(future.formatted("5")));
    var scalarNode = assertInstanceOf(UaVariableNode.class, node(readingPath));

    inventory.update(assets(future.formatted("<Nested>42</Nested>")));
    var objectNode = assertInstanceOf(UaObjectNode.class, node(readingPath));
    assertNotSame(scalarNode, objectNode);

    inventory.update(assets(future.formatted("<Nested>43</Nested>")));
    assertSame(objectNode, node(readingPath));
    assertEquals("43", value(readingPath + "/element/~native/Nested"));

    inventory.update(assets(future.formatted("9")));
    var scalarAgain = assertInstanceOf(UaVariableNode.class, node(readingPath));
    assertNotSame(objectNode, scalarAgain);
    assertEquals("9", value(readingPath));
  }

  @Test
  void detectsSubtleSameTimestampStructuralChangesWithoutRetainingXmlDom() throws Exception {
    // Verify Entry and AssetInventory do not retain Asset or XmlElement DOM trees.
    for (var field : AssetInventory.class.getDeclaredFields()) {
      assertNotEquals(Asset.class, field.getType());
      assertNotEquals(XmlElement.class, field.getType());
    }
    for (var nested : AssetInventory.class.getDeclaredClasses()) {
      for (var field : nested.getDeclaredFields()) {
        if ("Entry".equals(nested.getSimpleName())) {
          assertNotEquals(Asset.class, field.getType());
          assertNotEquals(XmlElement.class, field.getType());
        }
      }
    }

    String base =
        "<a:Box assetId=\"d1\" at a:k=\"1\" b:k=\"2\">before<a:First>1</a:First><a:Second>2</a:Second>after</a:Box>";
    inventory.update(assets(base));
    var root = assertInstanceOf(UaObjectNode.class, node("d1"));

    // Identical content (including reordered attributes) is a pure no-op.
    assertSame(AssetInventory.Prepared.NO_OP, inventory.prepare(assets(base), Integer.MAX_VALUE));
    String reorderedAttrs =
        "<a:Box assetId=\"d1\" at b:k=\"2\" a:k=\"1\">before<a:First>1</a:First><a:Second>2</a:Second>after</a:Box>";
    assertSame(
        AssetInventory.Prepared.NO_OP,
        inventory.prepare(assets(reorderedAttrs), Integer.MAX_VALUE));

    // Same timestamp, changed attribute value.
    inventory.update(assets(base.replace("a:k=\"1\"", "a:k=\"9\"")));
    assertSame(root, node("d1"));
    assertEquals("9", value("d1/attribute/urn%3Aa/k"));

    // Same timestamp, changed text segment boundary.
    inventory.update(
        assets(
            "<a:Box assetId=\"d1\" at a:k=\"9\" b:k=\"2\">before<a:First>1</a:First>mid<a:Second>2</a:Second>after</a:Box>"));
    assertEquals("beforemidafter", value("d1/#text"));

    // Same timestamp, swapped child order.
    String swapped =
        "<a:Box assetId=\"d1\" at a:k=\"9\" b:k=\"2\">before<a:Second>2</a:Second>mid<a:First>1</a:First>after</a:Box>";
    var swappedPrepared = inventory.prepare(assets(swapped), Integer.MAX_VALUE);
    assertNotSame(AssetInventory.Prepared.NO_OP, swappedPrepared);
    inventory.commit(swappedPrepared);
    String xmlAfterSwap = value("d1/property/Xml").toString();
    assertTrue(xmlAfterSwap.indexOf("Second") < xmlAfterSwap.indexOf("First"));

    // Same timestamp, changed vendor namespace URI.
    String changedNamespaceXml =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7"
            xmlns:a="urn:a-v2" xmlns:b="urn:b">
          <Header instanceId="1"/><Assets>
            <a:Box assetId="d1" timestamp="%s" a:k="9" b:k="2">before<a:Second>2</a:Second>mid<a:First>1</a:First>after</a:Box>
          </Assets>
        </MTConnectAssets>
        """
            .formatted(TIME);
    inventory.update(
        (Assets)
            MtConnectXml.parse(
                new ByteArrayInputStream(changedNamespaceXml.getBytes(StandardCharsets.UTF_8))));
    assertEquals("9", value("d1/attribute/urn%3Aa-v2/k"));
    absent("d1/attribute/urn%3Aa/k");
  }
}
