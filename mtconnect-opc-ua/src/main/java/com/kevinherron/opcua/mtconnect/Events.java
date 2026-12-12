package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.Observation;
import com.kevinherron.opcua.mtconnect.model.server.objects.MTConditionEventTypeNode;
import com.kevinherron.opcua.mtconnect.model.server.objects.MTMessageEventTypeNode;
import com.kevinherron.opcua.mtconnect.model.types.MTSeverityDataType;
import com.kevinherron.opcua.mtconnect.model.types.QualifierDataType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.slf4j.LoggerFactory;

/** OPC 30070 Amendment 1. A condition source can have many concurrent activations. */
final class Events {
  private final Nodes nodes;
  private final UaNode source;
  private final DataItem item;
  private final List<NodeId> ancestors;
  private final String device;
  private final NodeId classId;
  private final NodeId subclassId;
  private final UaVariableNode state;
  private final UaVariableNode codes;
  private final ConditionState conditions;
  private Observation lastMessage;

  Events(
      Nodes nodes,
      UaNode source,
      DataItem item,
      List<NodeId> hierarchy,
      String device,
      NodeId classId,
      NodeId subclassId) {
    this.nodes = nodes;
    this.source = source;
    this.item = item;
    ancestors = new ArrayList<>(hierarchy);
    ancestors.add(source.getNodeId());
    this.device = device;
    this.classId = classId;
    this.subclassId = subclassId;
    if (item.category().equals("CONDITION")) {
      conditions = new ConditionState(item.id(), this::publishCondition);
      state = nodes.property(source, nodes.local("State"), NodeIds.String, null);
      codes = nodes.property(source, nodes.local("ActiveCodes"), NodeIds.String, new String[0]);
    } else {
      conditions = null;
      state = null;
      codes = null;
    }
  }

  void bad(DataValue value) {
    if (conditions != null) {
      conditions.disable(
          value.statusCode(),
          value.sourceTime() == null ? Instant.now() : value.sourceTime().getJavaInstant());
      setBadSummary(value);
    }
  }

  void message(Observation observation) {
    if (observation.equals(lastMessage)) {
      return;
    }
    lastMessage = observation;
    fire(
        new NodeId(nodes.space.getNamespaceIndex(), UUID.randomUUID()),
        "MTMessageEventType",
        observation.timestamp(),
        observation.value(),
        1,
        event -> {
          String nativeCode = observation.element().attribute("nativeCode");
          if (nativeCode != null) {
            ((MTMessageEventTypeNode) event).setNativeCode(nativeCode);
          }
        });
  }

  void beginSnapshot() {
    if (conditions != null) {
      conditions.beginSnapshot();
    }
  }

  void endSnapshot(Instant created) {
    if (conditions != null && conditions.endSnapshot(created)) {
      updateState(new DateTime(created));
    }
  }

  void disable(StatusCode quality, Instant time) {
    conditions.disable(quality, time);
  }

  void condition(Observation observation, DateTime time) {
    StatusCode quality = conditions.accept(observation, time.getJavaInstant());
    if (quality.isGood()) {
      updateState(time);
    } else {
      setBadSummary(new DataValue(Variant.NULL_VALUE, quality, time));
    }
  }

  private void setBadSummary(DataValue value) {
    state.setValue(value);
    codes.setValue(value);
  }

  private void updateState(DateTime time) {
    state.setValue(new DataValue(new Variant(conditions.level()), StatusCode.GOOD, time));
    codes.setValue(new DataValue(new Variant(conditions.activeCodes()), StatusCode.GOOD, time));
  }

  private void publishCondition(ConditionState.Transition change) {
    boolean activated = change.severity() > 0;
    String condition =
        source.getNodeId().getIdentifier() + "/condition/" + Nodes.segment(change.key());
    fire(
        nodes.id(condition),
        "MTConditionEventType",
        change.time(),
        change.text(),
        change.severity(),
        e -> {
          var event = (MTConditionEventTypeNode) e;
          event.setConditionName(condition);
          event.setConditionClassId(classId);
          event.setConditionClassName(LocalizedText.english(Names.className(item.type())));
          if (subclassId != null) {
            event.setConditionSubClassId(new NodeId[] {subclassId});
            event.setConditionSubClassName(
                new LocalizedText[] {LocalizedText.english(Names.subclassName(item.subType()))});
          }

          event.setBranchId(NodeId.NULL_VALUE);
          event.setRetain(activated);
          boolean enabled = change.quality().isGood();
          event.setEnabledState(LocalizedText.english(enabled ? "Enabled" : "Disabled"));
          event.getEnabledStateNode().setId(enabled);
          event.setQuality(change.quality());
          event.setLastSeverity(ushort(change.previousSeverity()));
          event.setComment(event.getMessage());
          event.setClientUserId(device);
          event.setActiveState(LocalizedText.english(activated ? "Active" : "Inactive"));
          // Amendment 1 §9.4.1.1 identifies the measured item. SourceNode is still
          // the condition itself, including when the source is a forward reference.
          event.setDataItemId(item.source().map(s -> s.attribute("dataItemId")).orElse(item.id()));
          event.setMtTypeName(item.type());
          event.setMtSubTypeName(Objects.toString(item.subType(), ""));
          event.setMtSeverity(
              switch (change.severity()) {
                case 1000 -> MTSeverityDataType.Fault;
                case 500 -> MTSeverityDataType.Warning;
                default -> MTSeverityDataType.Normal;
              });
          // Table 13 identifies the outgoing clear by its code. Do not carry
          // attributes over to a synthetic clear or a communication failure.
          var xml = change.attributes();
          if (xml != null) {
            event.setNativeCode(xml.attribute("nativeCode"));
            event.setNativeSeverity(xml.attribute("nativeSeverity"));
            if ("HIGH".equals(xml.attribute("qualifier"))) {
              event.setQualifier(QualifierDataType.High);
            }
            if ("LOW".equals(xml.attribute("qualifier"))) {
              event.setQualifier(QualifierDataType.Low);
            }
          }
        });
  }

  private void fire(
      NodeId id,
      String type,
      Instant time,
      String text,
      int severity,
      Consumer<BaseEventTypeNode> fill) {
    var eventId = NonceUtil.generateNonce(16);
    var received = DateTime.now();
    var notification =
        new ConditionRefresh.Notification(
            id,
            nodes.model.id(type),
            ancestors,
            nodes.options,
            event -> {
              event.setEventId(eventId);
              event.setSourceNode(source.getNodeId());
              event.setSourceName(source.getBrowseName().getName());
              event.setTime(new DateTime(time));
              event.setReceiveTime(received);
              event.setMessage(LocalizedText.english(text));
              event.setSeverity(ushort(severity));
              fill.accept(event);
            });

    try {
      nodes.space.refresh.publish(
          notification,
          type.equals("MTConditionEventType") && severity > 0,
          event -> nodes.space.publish(event, notification));
    } catch (UaException | RuntimeException e) {
      LoggerFactory.getLogger(Events.class).warn("Unable to publish {} for {}", type, id, e);
    }
  }
}
