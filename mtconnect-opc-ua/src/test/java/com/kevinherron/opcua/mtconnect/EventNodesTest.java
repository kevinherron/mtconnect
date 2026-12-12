package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.MtConnectXml;
import com.kevinherron.mtconnect.Observation;
import com.kevinherron.mtconnect.Streams;
import com.kevinherron.mtconnect.XmlElement;
import com.kevinherron.opcua.mtconnect.model.server.objects.MTConditionEventTypeNode;
import com.kevinherron.opcua.mtconnect.model.types.MTSeverityDataType;
import com.kevinherron.opcua.mtconnect.model.types.QualifierDataType;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.events.EventContentFilter;
import org.eclipse.milo.opcua.sdk.server.events.FilterContext;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.FilterOperator;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventNodesTest {
  private static final String PROBE =
      """
      <MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.5">
        <Header instanceId="1"/>
        <Devices><Device id="d" name="Mill" uuid="Mill1">
          <DataItems>
            <DataItem id="message" type="MESSAGE" category="EVENT"/>
          </DataItems>
          <Components><Axes id="axes"><Components>
            <Linear id="x" name="X">
              <DataItems>
                <DataItem id="warning" category="CONDITION" type="TEMPERATURE" subType="ACTUAL"/>
              </DataItems>
            </Linear>
            <Linear id="y" name="Y">
              <DataItems>
                <DataItem id="other" category="CONDITION" type="SYSTEM"/>
              </DataItems>
            </Linear>
          </Components></Axes></Components>
        </Device></Devices>
      </MTConnectDevices>
      """;

  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
  private CompanionModel model;
  private FilterContext filterContext;

  @BeforeAll
  void start(@TempDir Path dir) {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(new FileBasedCertificateQuarantine(dir.toFile())))
            .build();
    server = new OpcUaServer(config, profile -> null);
    server.getNamespaceTable().add("urn:test:unrelated");
    namespace = MtConnectNamespace.create(server);
    namespace.startup();
    space = new InstanceSpace(server);
    space.startup();
    model = new CompanionModel(space, namespace);
    server.getEventFactory().startup();
    filterContext =
        new FilterContext() {
          @Override
          public OpcUaServer getServer() {
            return server;
          }

          @Override
          public Optional<Session> getSession() {
            return Optional.empty();
          }
        };
  }

  @AfterAll
  void close() {
    server.getEventFactory().shutdown();
    space.shutdown();
    namespace.shutdown();
    server.shutdown().join();
  }

  @Test
  void conditionEventMatchesEventFactoryAcrossEventContentFilterAndGetters() throws Exception {
    UShort companionNs = namespace.getNamespaceIndex();
    NodeId conditionTypeId = model.id("MTConditionEventType");
    NodeId messageTypeId = model.id("MTMessageEventType");
    NodeId classId = model.id("TemperatureClassType");
    NodeId subClassId = model.id("ActualSubClassType");
    NodeId conditionId = new NodeId(space.getNamespaceIndex(), "agent/a/condition/A1");
    NodeId sourceNode = new NodeId(space.getNamespaceIndex(), "agent/a/item/warning");
    ByteString eventId = EventNodes.nextEventId();
    DateTime time = new DateTime(Instant.parse("2026-01-02T03:04:05Z"));
    DateTime receiveTime = new DateTime(Instant.parse("2026-01-02T03:04:06Z"));
    LocalizedText message = LocalizedText.english("Spindle hot");
    LocalizedText className = LocalizedText.english("TemperatureClassType");
    NodeId[] subClassIds = new NodeId[] {subClassId};
    LocalizedText[] subClassNames =
        new LocalizedText[] {LocalizedText.english("ActualSubClassType")};

    var notification =
        new ConditionRefresh.Notification(
            conditionId,
            conditionTypeId,
            eventId,
            sourceNode,
            "TemperatureCondition",
            time,
            receiveTime,
            message,
            ushort(1000),
            "agent/a/condition/A1",
            classId,
            className,
            subClassIds,
            subClassNames,
            true,
            true,
            StatusCode.GOOD,
            ushort(500),
            "Mill",
            "temp",
            "TEMPERATURE",
            "ACTUAL",
            MTSeverityDataType.Fault,
            "A1",
            "7",
            QualifierDataType.High,
            Set.of(sourceNode),
            MtConnectBinding.AgentOptions.DEFAULT);

    MTConditionEventTypeNode light = space.eventNodes.conditionEvent(notification);

    // Direct Java getters and node getters.
    assertEquals(conditionId, light.getNodeId());
    assertEquals(eventId, light.getEventId());
    assertEquals(conditionTypeId, light.getEventType());
    assertEquals(sourceNode, light.getSourceNode());
    assertEquals("TemperatureCondition", light.getSourceName());
    assertEquals(time, light.getTime());
    assertEquals(receiveTime, light.getReceiveTime());
    assertEquals(message, light.getMessage());
    assertEquals(ushort(1000), light.getSeverity());
    assertEquals("agent/a/condition/A1", light.getConditionName());
    assertEquals(classId, light.getConditionClassId());
    assertEquals(className, light.getConditionClassName());
    assertArrayEquals(subClassIds, light.getConditionSubClassId());
    assertArrayEquals(subClassNames, light.getConditionSubClassName());
    assertEquals(NodeId.NULL_VALUE, light.getBranchId());
    assertEquals(Boolean.TRUE, light.getRetain());
    assertEquals(LocalizedText.english("Enabled"), light.getEnabledState());
    assertEquals(Boolean.TRUE, light.getEnabledStateNode().getId());
    assertSame(light.getEnabledStateNode(), light.getEnabledStateNode());
    assertEquals(StatusCode.GOOD, light.getQuality());
    assertEquals(ushort(500), light.getLastSeverity());
    assertEquals(message, light.getComment());
    assertEquals("Mill", light.getClientUserId());
    assertEquals(LocalizedText.english("Active"), light.getActiveState());
    assertEquals("temp", light.getDataItemId());
    assertEquals("TEMPERATURE", light.getMtTypeName());
    assertEquals("ACTUAL", light.getMtSubTypeName());
    assertEquals(MTSeverityDataType.Fault, light.getMtSeverity());
    assertEquals("A1", light.getNativeCode());
    assertEquals("7", light.getNativeSeverity());
    assertEquals(QualifierDataType.High, light.getQualifier());

    SimpleAttributeOperand[] select =
        new SimpleAttributeOperand[] {
          baseField("EventId"),
          baseField("EventType"),
          baseField("SourceNode"),
          baseField("SourceName"),
          baseField("Time"),
          baseField("ReceiveTime"),
          baseField("Message"),
          baseField("Severity"),
          new SimpleAttributeOperand(
              NodeIds.ConditionType, new QualifiedName[0], AttributeId.NodeId.uid(), null),
          condField("ConditionName"),
          condField("ConditionClassId"),
          condField("ConditionClassName"),
          condField("ConditionSubClassId"),
          new SimpleAttributeOperand(
              NodeIds.ConditionType,
              new QualifiedName[] {new QualifiedName(0, "ConditionSubClassId")},
              AttributeId.Value.uid(),
              "0"),
          condField("ConditionSubClassName"),
          condField("BranchId"),
          condField("Retain"),
          condField("ClientUserId"),
          condField("EnabledState"),
          new SimpleAttributeOperand(
              NodeIds.ConditionType,
              new QualifiedName[] {
                new QualifiedName(0, "EnabledState"), new QualifiedName(0, "Id")
              },
              AttributeId.Value.uid(),
              null),
          condField("Quality"),
          condField("LastSeverity"),
          condField("Comment"),
          mtField(conditionTypeId, companionNs, "ActiveState"),
          mtField(conditionTypeId, companionNs, "DataItemId"),
          mtField(conditionTypeId, companionNs, "MTSeverity"),
          mtField(conditionTypeId, companionNs, "MTSubTypeName"),
          mtField(conditionTypeId, companionNs, "MTTypeName"),
          mtField(conditionTypeId, companionNs, "NativeCode"),
          mtField(conditionTypeId, companionNs, "NativeSeverity"),
          mtField(conditionTypeId, companionNs, "Qualifier")
        };

    var filterResult =
        EventContentFilter.validate(
            filterContext, new EventFilter(select, new ContentFilter(null)));
    for (StatusCode status : filterResult.getSelectClauseResults()) {
      assertTrue(status.isGood(), "Unexpected select clause status: " + status);
    }

    Variant[] lightSelected = EventContentFilter.select(filterContext, select, light);

    // Compare against a real EventFactory-instantiated node with identical fields.
    var reference =
        (MTConditionEventTypeNode)
            server.getEventFactory().createEvent(conditionId, conditionTypeId);
    try {
      reference.setEventId(eventId);
      reference.setSourceNode(sourceNode);
      reference.setSourceName("TemperatureCondition");
      reference.setTime(time);
      reference.setReceiveTime(receiveTime);
      reference.setMessage(message);
      reference.setSeverity(ushort(1000));
      reference.setConditionName("agent/a/condition/A1");
      reference.setConditionClassId(classId);
      reference.setConditionClassName(className);
      reference.setConditionSubClassId(subClassIds);
      reference.setConditionSubClassName(subClassNames);
      reference.setBranchId(NodeId.NULL_VALUE);
      reference.setRetain(true);
      reference.setEnabledState(LocalizedText.english("Enabled"));
      reference.getEnabledStateNode().setId(true);
      reference.setQuality(StatusCode.GOOD);
      reference.setLastSeverity(ushort(500));
      reference.setComment(message);
      reference.setClientUserId("Mill");
      reference.setActiveState(LocalizedText.english("Active"));
      reference.setDataItemId("temp");
      reference.setMtSeverity(MTSeverityDataType.Fault);
      reference.setMtSubTypeName("ACTUAL");
      reference.setMtTypeName("TEMPERATURE");
      reference.setNativeCode("A1");
      reference.setNativeSeverity("7");
      reference.setQualifier(QualifierDataType.High);

      Variant[] referenceSelected = EventContentFilter.select(filterContext, select, reference);
      assertEquals(referenceSelected.length, lightSelected.length);
      for (int i = 0; i < referenceSelected.length; i++) {
        Object expected = referenceSelected[i].value();
        Object actual = lightSelected[i].value();
        if (expected instanceof Object[] expectedArray) {
          assertArrayEquals(expectedArray, assertInstanceOf(Object[].class, actual), "field " + i);
        } else {
          assertEquals(expected, actual, "field " + i);
        }
      }
    } finally {
      reference.delete();
    }

    // OfType and value-comparison where clauses.
    assertTrue(evaluateOfType(light, NodeIds.BaseEventType));
    assertTrue(evaluateOfType(light, NodeIds.ConditionType));
    assertTrue(evaluateOfType(light, conditionTypeId));
    assertFalse(evaluateOfType(light, messageTypeId));
    assertFalse(evaluateOfType(light, NodeIds.RefreshStartEventType));
    assertFalse(evaluateOfType(light, NodeIds.RefreshEndEventType));

    assertTrue(
        evaluateEquals(
            light,
            new SimpleAttributeOperand(
                NodeIds.ConditionType,
                new QualifiedName[] {
                  new QualifiedName(0, "EnabledState"), new QualifiedName(0, "Id")
                },
                AttributeId.Value.uid(),
                null),
            true));
    assertTrue(evaluateEquals(light, mtField(conditionTypeId, companionNs, "NativeCode"), "A1"));
    assertFalse(
        evaluateEquals(light, mtField(conditionTypeId, companionNs, "NativeCode"), "OTHER"));
  }

  @Test
  void conditionEventHandlesDisabledClearedAndNullOptionalFields() throws Exception {
    UShort companionNs = namespace.getNamespaceIndex();
    NodeId conditionTypeId = model.id("MTConditionEventType");
    NodeId conditionId = new NodeId(space.getNamespaceIndex(), "agent/a/condition/cleared");
    NodeId sourceNode = new NodeId(space.getNamespaceIndex(), "agent/a/item/warning");
    var offline = new StatusCode(StatusCodes.Bad_NotConnected);

    var notification =
        new ConditionRefresh.Notification(
            conditionId,
            conditionTypeId,
            EventNodes.nextEventId(),
            sourceNode,
            "TemperatureCondition",
            DateTime.now(),
            DateTime.now(),
            EventNodes.EMPTY_TEXT,
            ushort(0),
            "agent/a/condition/cleared",
            model.id("TemperatureClassType"),
            LocalizedText.english("TemperatureClassType"),
            null,
            null,
            false,
            false,
            offline,
            ushort(1000),
            "Mill",
            "temp",
            "TEMPERATURE",
            "",
            MTSeverityDataType.Normal,
            null,
            null,
            null,
            Set.of(sourceNode),
            MtConnectBinding.AgentOptions.DEFAULT);

    MTConditionEventTypeNode event = space.eventNodes.conditionEvent(notification);
    assertEquals(Boolean.FALSE, event.getRetain());
    assertEquals(LocalizedText.english("Disabled"), event.getEnabledState());
    assertEquals(Boolean.FALSE, event.getEnabledStateNode().getId());
    assertEquals(LocalizedText.english("Inactive"), event.getActiveState());
    assertEquals(offline, event.getQuality());
    assertNull(event.getConditionSubClassId());
    assertNull(event.getConditionSubClassName());
    assertNull(event.getNativeCode());
    assertNull(event.getNativeSeverity());
    assertNull(event.getQualifier());

    SimpleAttributeOperand[] select =
        new SimpleAttributeOperand[] {
          new SimpleAttributeOperand(
              NodeIds.ConditionType,
              new QualifiedName[] {
                new QualifiedName(0, "EnabledState"), new QualifiedName(0, "Id")
              },
              AttributeId.Value.uid(),
              null),
          condField("Retain"),
          condField("Quality"),
          condField("ConditionSubClassId"),
          mtField(conditionTypeId, companionNs, "ActiveState"),
          mtField(conditionTypeId, companionNs, "NativeCode"),
          mtField(conditionTypeId, companionNs, "NativeSeverity"),
          mtField(conditionTypeId, companionNs, "Qualifier")
        };

    Variant[] values = EventContentFilter.select(filterContext, select, event);
    assertEquals(Boolean.FALSE, values[0].value());
    assertEquals(Boolean.FALSE, values[1].value());
    assertEquals(offline, values[2].value());
    assertNull(values[3].value());
    assertEquals(LocalizedText.english("Inactive"), values[4].value());
    assertNull(values[5].value());
    assertNull(values[6].value());
    assertNull(values[7].value());

    assertTrue(evaluateIsNull(event, mtField(conditionTypeId, companionNs, "NativeCode")));
    assertTrue(
        evaluateEquals(
            event,
            new SimpleAttributeOperand(
                NodeIds.ConditionType,
                new QualifiedName[] {
                  new QualifiedName(0, "EnabledState"), new QualifiedName(0, "Id")
                },
                AttributeId.Value.uid(),
                null),
            false));
  }

  @Test
  void messageAndRefreshMarkerEventsMatchEventContentFilterAndGetters() throws Exception {
    UShort companionNs = namespace.getNamespaceIndex();
    NodeId conditionTypeId = model.id("MTConditionEventType");
    NodeId messageTypeId = model.id("MTMessageEventType");
    NodeId sourceNode = new NodeId(space.getNamespaceIndex(), "agent/a/item/message");
    ByteString eventId = EventNodes.nextEventId();
    DateTime time = new DateTime(Instant.parse("2026-01-02T03:04:05Z"));
    DateTime receiveTime = new DateTime(Instant.parse("2026-01-02T03:04:06Z"));

    var message =
        space.eventNodes.messageEvent(
            new NodeId(space.getNamespaceIndex(), EventNodes.nextEphemeralUuid()),
            messageTypeId,
            eventId,
            sourceNode,
            "Message",
            time,
            receiveTime,
            LocalizedText.english("Change tool"),
            "M42");
    var messageNoCode =
        space.eventNodes.messageEvent(
            new NodeId(space.getNamespaceIndex(), EventNodes.nextEphemeralUuid()),
            messageTypeId,
            EventNodes.nextEventId(),
            sourceNode,
            "Message",
            time,
            receiveTime,
            LocalizedText.english("Ready"),
            null);
    var refreshStart = space.eventNodes.refreshStartEvent();
    var refreshEnd = space.eventNodes.refreshEndEvent();

    assertEquals(eventId, message.getEventId());
    assertEquals(messageTypeId, message.getEventType());
    assertEquals(sourceNode, message.getSourceNode());
    assertEquals("Message", message.getSourceName());
    assertEquals(time, message.getTime());
    assertEquals(receiveTime, message.getReceiveTime());
    assertEquals(LocalizedText.english("Change tool"), message.getMessage());
    assertEquals(ushort(1), message.getSeverity());
    assertEquals("M42", message.getNativeCode());
    assertNull(messageNoCode.getNativeCode());

    assertEquals(NodeIds.RefreshStartEventType, refreshStart.getEventType());
    assertEquals(NodeIds.Server, refreshStart.getSourceNode());
    assertEquals("Server", refreshStart.getSourceName());
    assertEquals(LocalizedText.english("RefreshStart"), refreshStart.getMessage());
    assertEquals(ushort(0), refreshStart.getSeverity());
    assertEquals(NodeIds.RefreshEndEventType, refreshEnd.getEventType());
    assertEquals(LocalizedText.english("RefreshEnd"), refreshEnd.getMessage());

    SimpleAttributeOperand[] select =
        new SimpleAttributeOperand[] {
          baseField("EventType"),
          baseField("EventId"),
          baseField("SourceNode"),
          baseField("SourceName"),
          baseField("Time"),
          baseField("ReceiveTime"),
          baseField("Message"),
          baseField("Severity"),
          mtField(messageTypeId, companionNs, "NativeCode"),
          new SimpleAttributeOperand(
              NodeIds.ConditionType, new QualifiedName[0], AttributeId.NodeId.uid(), null),
          mtField(conditionTypeId, companionNs, "ActiveState")
        };

    Variant[] msgValues = EventContentFilter.select(filterContext, select, message);
    assertEquals(messageTypeId, msgValues[0].value());
    assertEquals(eventId, msgValues[1].value());
    assertEquals(sourceNode, msgValues[2].value());
    assertEquals("Message", msgValues[3].value());
    assertEquals(time, msgValues[4].value());
    assertEquals(receiveTime, msgValues[5].value());
    assertEquals(LocalizedText.english("Change tool"), msgValues[6].value());
    assertEquals(ushort(1), msgValues[7].value());
    assertEquals("M42", msgValues[8].value());
    assertNull(msgValues[9].value());
    assertNull(msgValues[10].value());

    Variant[] noCodeValues = EventContentFilter.select(filterContext, select, messageNoCode);
    assertNull(noCodeValues[8].value());

    Variant[] startValues = EventContentFilter.select(filterContext, select, refreshStart);
    assertEquals(NodeIds.RefreshStartEventType, startValues[0].value());
    assertEquals(NodeIds.Server, startValues[2].value());
    assertEquals("Server", startValues[3].value());
    assertEquals(LocalizedText.english("RefreshStart"), startValues[6].value());
    assertEquals(ushort(0), startValues[7].value());
    assertNull(startValues[8].value());
    assertNull(startValues[9].value());

    Variant[] endValues = EventContentFilter.select(filterContext, select, refreshEnd);
    assertEquals(NodeIds.RefreshEndEventType, endValues[0].value());
    assertEquals(LocalizedText.english("RefreshEnd"), endValues[6].value());

    assertTrue(evaluateOfType(message, NodeIds.BaseEventType));
    assertTrue(evaluateOfType(message, messageTypeId));
    assertFalse(evaluateOfType(message, NodeIds.ConditionType));
    assertFalse(evaluateOfType(message, conditionTypeId));

    assertTrue(evaluateOfType(refreshStart, NodeIds.BaseEventType));
    assertTrue(evaluateOfType(refreshStart, NodeIds.SystemEventType));
    assertTrue(evaluateOfType(refreshStart, NodeIds.RefreshStartEventType));
    assertFalse(evaluateOfType(refreshStart, NodeIds.RefreshEndEventType));
    assertFalse(evaluateOfType(refreshStart, NodeIds.ConditionType));

    assertTrue(evaluateOfType(refreshEnd, NodeIds.BaseEventType));
    assertTrue(evaluateOfType(refreshEnd, NodeIds.SystemEventType));
    assertTrue(evaluateOfType(refreshEnd, NodeIds.RefreshEndEventType));
    assertFalse(evaluateOfType(refreshEnd, NodeIds.RefreshStartEventType));
    assertFalse(evaluateOfType(refreshEnd, NodeIds.ConditionType));
  }

  @Test
  void eventIdsAreUniqueSixteenByteValuesUnderConcurrency() throws Exception {
    int threads = 4;
    int perThread = 2500;
    var pool = Executors.newFixedThreadPool(threads);
    try {
      var start = new CountDownLatch(1);
      var futures = new ArrayList<java.util.concurrent.Future<List<ByteString>>>();
      for (int t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  var ids = new ArrayList<ByteString>(perThread);
                  for (int i = 0; i < perThread; i++) {
                    ids.add(EventNodes.nextEventId());
                  }
                  return ids;
                }));
      }
      start.countDown();
      var all = new HashSet<ByteString>(threads * perThread * 2);
      for (var future : futures) {
        for (ByteString id : future.get(10, TimeUnit.SECONDS)) {
          assertEquals(16, id.length());
          assertTrue(all.add(id), "Duplicate EventId generated");
        }
      }
      assertEquals(threads * perThread, all.size());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void indexedEventFanoutDeliversOnlyToMatchingAncestorsAndSkipsRestrictedAgentsWithoutTargets()
      throws IOException {
    var devices = (Devices) MtConnectXml.parse(input(PROBE));
    var restrictedOptions =
        new MtConnectBinding.AgentOptions(Optional.empty(), node -> {}, Optional::isPresent);
    var graph =
        new DeviceGraph(new Nodes(space, model, restrictedOptions), "agent/fanout", devices);
    graph.install(null);

    String root = "agent/fanout/device/Mill1";
    NodeId deviceId = new NodeId(space.getNamespaceIndex(), root);
    NodeId xId = new NodeId(space.getNamespaceIndex(), root + "/component/x");
    NodeId yId = new NodeId(space.getNamespaceIndex(), root + "/component/y");
    NodeId warningId = new NodeId(space.getNamespaceIndex(), root + "/item/warning");
    NodeId conditionId = new NodeId(space.getNamespaceIndex(), root + "/item/warning/condition/A");

    // Restricted agent with 0 registered EventItems skips event delivery, even for messages.
    assertFalse(space.hasEventTargets(List.of(deviceId, xId, warningId), restrictedOptions, false));

    var deviceReceived = new ArrayList<BaseEventTypeNode>();
    var xReceived = new ArrayList<BaseEventTypeNode>();
    var xDisabledReceived = new ArrayList<BaseEventTypeNode>();
    var yReceived = new ArrayList<BaseEventTypeNode>();
    var warningReceived = new ArrayList<BaseEventTypeNode>();

    var allowAllOptions = MtConnectBinding.AgentOptions.DEFAULT;
    var openGraph =
        new DeviceGraph(new Nodes(space, model, allowAllOptions), "agent/open", devices);
    openGraph.install(null);

    String openRoot = "agent/open/device/Mill1";
    NodeId openDevice = new NodeId(space.getNamespaceIndex(), openRoot);
    NodeId openX = new NodeId(space.getNamespaceIndex(), openRoot + "/component/x");
    NodeId openY = new NodeId(space.getNamespaceIndex(), openRoot + "/component/y");
    NodeId openWarning = new NodeId(space.getNamespaceIndex(), openRoot + "/item/warning");

    EventItem deviceItem = recordingItem(openDevice, MonitoringMode.Reporting, deviceReceived::add);
    EventItem xItem = recordingItem(openX, MonitoringMode.Reporting, xReceived::add);
    EventItem xDisabled = recordingItem(openX, MonitoringMode.Disabled, xDisabledReceived::add);
    EventItem yItem = recordingItem(openY, MonitoringMode.Reporting, yReceived::add);
    EventItem warningItem =
        recordingItem(openWarning, MonitoringMode.Reporting, warningReceived::add);

    space.onEventItemsCreated(List.of(deviceItem, xItem, xDisabled, yItem, warningItem));
    try {
      openGraph.apply(
          streams(
              """
              <Events><Message at sequence="1" dataItemId="message" nativeCode="M1">Hello</Message></Events>
              <Condition><Warning at sequence="2" dataItemId="warning" nativeCode="A">Hot</Warning></Condition>
              """),
          true);

      // Device sees both message (under device) and condition (under x -> warning).
      assertEquals(2, deviceReceived.size());
      // x and warning only see the condition originating under x.
      assertEquals(1, xReceived.size());
      assertEquals("Hot", xReceived.get(0).getMessage().getText());
      assertEquals(1, warningReceived.size());
      assertEquals("Hot", warningReceived.get(0).getMessage().getText());
      // Disabled item and unrelated y component receive nothing.
      assertTrue(xDisabledReceived.isEmpty());
      assertTrue(yReceived.isEmpty());

      // Removing xItem stops delivery to xItem while keeping device and warning active.
      space.onEventItemsDeleted(List.of(xItem));
      openGraph.apply(
          streams(
              """
              <Condition><Fault at sequence="3" dataItemId="warning" nativeCode="A">Hotter</Fault></Condition>
              """),
          false);
      assertEquals(3, deviceReceived.size());
      assertEquals(1, xReceived.size());
      assertEquals(2, warningReceived.size());
      assertTrue(yReceived.isEmpty());

      // Restricted agent with installed refresh still retains active conditions with no
      // subscribers,
      // removes them on clear, and never retains messages.
      space.refresh.install();
      try {
        graph.apply(
            streams(
                """
                <Events><Message at sequence="1" dataItemId="message">Ignored</Message></Events>
                <Condition><Warning at sequence="2" dataItemId="warning" nativeCode="A">Retained</Warning></Condition>
                """),
            true);
        var retained = space.refresh.retained(conditionId);
        assertNotNull(retained);
        assertEquals("Retained", retained.message().getText());
        assertEquals("A", retained.nativeCode());

        graph.apply(
            streams(
                """
                <Condition><Normal at sequence="3" dataItemId="warning" nativeCode="A">Clear</Normal></Condition>
                """),
            false);
        assertNull(space.refresh.retained(conditionId));
      } finally {
        space.refresh.close();
      }
    } finally {
      space.onEventItemsDeleted(List.of(deviceItem, xDisabled, yItem, warningItem));
      openGraph.remove();
      graph.remove();
    }
  }

  @Test
  void conditionRefreshNotificationIsFlatAndSupportsConcurrentRetainRemoveReplay()
      throws Exception {
    for (var component : ConditionRefresh.Notification.class.getRecordComponents()) {
      Class<?> type = component.getType();
      assertFalse(Consumer.class.isAssignableFrom(type), "Must not store closure: " + component);
      assertNotEquals(Events.class, type);
      assertNotEquals(Nodes.class, type);
      assertNotEquals(ConditionState.class, type);
      assertNotEquals(Observation.class, type);
      assertNotEquals(XmlElement.class, type);
    }

    var localRefresh = new ConditionRefresh(server, space.eventNodes);
    localRefresh.install();
    try {
      NodeId conditionTypeId = model.id("MTConditionEventType");
      NodeId classId = model.id("TemperatureClassType");
      NodeId deviceId = new NodeId(space.getNamespaceIndex(), "agent/c/device/d");
      NodeId sourceNode = new NodeId(space.getNamespaceIndex(), "agent/c/item/warning");
      Set<NodeId> ancestors = Set.of(deviceId, sourceNode);

      var notifications = new ArrayList<ConditionRefresh.Notification>();
      for (int i = 0; i < 64; i++) {
        NodeId id = new NodeId(space.getNamespaceIndex(), "agent/c/item/warning/condition/" + i);
        notifications.add(
            new ConditionRefresh.Notification(
                id,
                conditionTypeId,
                EventNodes.nextEventId(),
                sourceNode,
                "TempCondition",
                DateTime.now(),
                DateTime.now(),
                LocalizedText.english("Alarm " + i),
                ushort(500),
                "agent/c/item/warning/condition/" + i,
                classId,
                LocalizedText.english("TemperatureClassType"),
                null,
                null,
                true,
                true,
                StatusCode.GOOD,
                ushort(0),
                "Mill",
                "warning",
                "TEMPERATURE",
                "",
                MTSeverityDataType.Warning,
                "C" + i,
                null,
                null,
                ancestors,
                MtConnectBinding.AgentOptions.DEFAULT));
      }

      var failure = new AtomicReference<Throwable>();
      var pool = Executors.newFixedThreadPool(3);
      var start = new CountDownLatch(1);
      try {
        var writer =
            pool.submit(
                () -> {
                  try {
                    start.await();
                    for (int round = 0; round < 200; round++) {
                      for (var n : notifications) {
                        localRefresh.retain(n);
                      }
                      for (int i = 0; i < notifications.size(); i += 2) {
                        localRefresh.remove(notifications.get(i).id());
                      }
                    }
                  } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                  }
                });
        var replayer =
            pool.submit(
                () -> {
                  try {
                    start.await();
                    for (int round = 0; round < 100; round++) {
                      var seen = new CopyOnWriteArrayList<NodeId>();
                      EventItem item =
                          recordingItem(
                              deviceId,
                              MonitoringMode.Reporting,
                              event -> seen.add(event.getEventType()));
                      localRefresh.replay(List.of(item));
                      assertTrue(seen.size() >= 2);
                      assertEquals(NodeIds.RefreshStartEventType, seen.get(0));
                      assertEquals(NodeIds.RefreshEndEventType, seen.get(seen.size() - 1));
                    }
                  } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                  }
                });
        start.countDown();
        writer.get(15, TimeUnit.SECONDS);
        replayer.get(15, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }
      assertNull(failure.get(), () -> "Concurrent refresh failed: " + failure.get());
    } finally {
      localRefresh.close();
    }
  }

  private EventItem recordingItem(
      NodeId nodeId, MonitoringMode mode, Consumer<BaseEventTypeNode> sink) {
    return new MonitoredEventItem(
        server,
        null,
        uint(1),
        uint(1),
        new ReadValueId(nodeId, AttributeId.EventNotifier.uid(), null, null),
        mode,
        TimestampsToReturn.Both,
        uint(1),
        0,
        uint(16),
        true) {
      @Override
      public void onEvent(BaseEventTypeNode eventNode) {
        sink.accept(eventNode);
      }
    };
  }

  private boolean evaluateOfType(BaseEventTypeNode event, NodeId typeId) throws Exception {
    var where =
        new ContentFilter(
            new ContentFilterElement[] {
              new ContentFilterElement(
                  FilterOperator.OfType,
                  new ExtensionObject[] {
                    ExtensionObject.encode(
                        server.getStaticEncodingContext(), new LiteralOperand(new Variant(typeId)))
                  })
            });
    return EventContentFilter.evaluate(filterContext, where, event);
  }

  private boolean evaluateEquals(
      BaseEventTypeNode event, SimpleAttributeOperand operand, Object expected) throws Exception {
    var where =
        new ContentFilter(
            new ContentFilterElement[] {
              new ContentFilterElement(
                  FilterOperator.Equals,
                  new ExtensionObject[] {
                    ExtensionObject.encode(server.getStaticEncodingContext(), operand),
                    ExtensionObject.encode(
                        server.getStaticEncodingContext(),
                        new LiteralOperand(new Variant(expected)))
                  })
            });
    return EventContentFilter.evaluate(filterContext, where, event);
  }

  private boolean evaluateIsNull(BaseEventTypeNode event, SimpleAttributeOperand operand)
      throws Exception {
    var where =
        new ContentFilter(
            new ContentFilterElement[] {
              new ContentFilterElement(
                  FilterOperator.IsNull,
                  new ExtensionObject[] {
                    ExtensionObject.encode(server.getStaticEncodingContext(), operand)
                  })
            });
    return EventContentFilter.evaluate(filterContext, where, event);
  }

  private static SimpleAttributeOperand baseField(String name) {
    return new SimpleAttributeOperand(
        NodeIds.BaseEventType,
        new QualifiedName[] {new QualifiedName(0, name)},
        AttributeId.Value.uid(),
        null);
  }

  private static SimpleAttributeOperand condField(String name) {
    return new SimpleAttributeOperand(
        NodeIds.ConditionType,
        new QualifiedName[] {new QualifiedName(0, name)},
        AttributeId.Value.uid(),
        null);
  }

  private static SimpleAttributeOperand mtField(NodeId typeId, UShort ns, String name) {
    return new SimpleAttributeOperand(
        typeId, new QualifiedName[] {new QualifiedName(ns, name)}, AttributeId.Value.uid(), null);
  }

  private static ByteArrayInputStream input(String xml) {
    return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static Streams streams(String body) throws IOException {
    String xml =
        """
        <MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.5">
          <Header instanceId="1" nextSequence="9" creationTime="2025-01-01T00:00:05Z"/>
          <Streams><DeviceStream uuid="Mill1"><ComponentStream componentId="d">
            %s
          </ComponentStream></DeviceStream></Streams>
        </MTConnectStreams>
        """
            .formatted(body.replace(" at ", " timestamp=\"2025-01-01T00:00:01Z\" "));
    return (Streams) MtConnectXml.parse(input(xml));
  }
}
