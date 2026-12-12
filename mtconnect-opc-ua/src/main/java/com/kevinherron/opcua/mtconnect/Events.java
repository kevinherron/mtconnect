package com.kevinherron.opcua.mtconnect;

import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.Observation;
import com.kevinherron.opcua.mtconnect.model.types.MTSeverityDataType;
import com.kevinherron.opcua.mtconnect.model.types.QualifierDataType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.slf4j.LoggerFactory;

/** OPC 30070 Amendment 1. A condition source can have many concurrent activations. */
final class Events {
  private static final Variant LEVEL_NORMAL = new Variant("Normal");
  private static final Variant LEVEL_WARNING = new Variant("Warning");
  private static final Variant LEVEL_FAULT = new Variant("Fault");
  private static final Variant EMPTY_CODES = new Variant(new String[0]);

  private final Nodes nodes;
  private final NodeId sourceId;
  private final String sourceName;
  private final List<NodeId> ancestors;
  private final Set<NodeId> ancestorSet;
  private final String device;
  private final NodeId eventTypeId;
  private final NodeId classId;
  private final LocalizedText classNameText;
  private final NodeId[] subClassIds;
  private final LocalizedText[] subClassNames;
  private final String dataItemId;
  private final String mtTypeName;
  private final String mtSubTypeName;
  private final String conditionPrefix;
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
    this.sourceId = source.getNodeId();
    this.sourceName = source.getBrowseName().getName();
    var chain = new ArrayList<NodeId>(hierarchy.size() + 1);
    chain.addAll(hierarchy);
    chain.add(sourceId);
    this.ancestors = List.copyOf(chain);
    this.ancestorSet = Set.copyOf(chain);
    this.device = device;
    this.classId = classId;
    if (item.category().equals("CONDITION")) {
      eventTypeId = nodes.model.id("MTConditionEventType");
      classNameText = LocalizedText.english(Names.className(item.type()));
      if (subclassId != null) {
        subClassIds = new NodeId[] {subclassId};
        subClassNames =
            new LocalizedText[] {LocalizedText.english(Names.subclassName(item.subType()))};
      } else {
        subClassIds = null;
        subClassNames = null;
      }
      dataItemId = item.source().map(s -> s.attribute("dataItemId")).orElse(item.id());
      mtTypeName = item.type();
      mtSubTypeName = Objects.toString(item.subType(), "");
      conditionPrefix = sourceId.getIdentifier() + "/condition/";
      conditions = new ConditionState(item.id(), this::publishCondition);
      state = nodes.property(source, nodes.local("State"), NodeIds.String, null);
      codes = nodes.property(source, nodes.local("ActiveCodes"), NodeIds.String, new String[0]);
    } else {
      eventTypeId = nodes.model.id("MTMessageEventType");
      classNameText = null;
      subClassIds = null;
      subClassNames = null;
      dataItemId = null;
      mtTypeName = null;
      mtSubTypeName = null;
      conditionPrefix = null;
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
    boolean allowServerWide = nodes.options.allowEvents().test(Optional.empty());
    if (!nodes.space.hasEventTargets(ancestors, nodes.options, allowServerWide)) {
      return;
    }

    NodeId id = new NodeId(nodes.space.getNamespaceIndex(), EventNodes.nextEphemeralUuid());
    try {
      var event =
          nodes.space.eventNodes.messageEvent(
              id,
              eventTypeId,
              EventNodes.nextEventId(),
              sourceId,
              sourceName,
              new DateTime(observation.timestamp()),
              DateTime.now(),
              localizedText(observation.value()),
              observation.element().attribute("nativeCode"));
      nodes.space.publish(event, ancestors, nodes.options, allowServerWide);
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(Events.class)
          .warn("Unable to publish MTMessageEventType for {}", id, e);
    }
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
    Variant levelVariant =
        switch (conditions.level()) {
          case "Fault" -> LEVEL_FAULT;
          case "Warning" -> LEVEL_WARNING;
          default -> LEVEL_NORMAL;
        };
    String[] activeCodes = conditions.activeCodes();
    Variant codesVariant = activeCodes.length == 0 ? EMPTY_CODES : new Variant(activeCodes);
    state.setValue(new DataValue(levelVariant, StatusCode.GOOD, time));
    codes.setValue(new DataValue(codesVariant, StatusCode.GOOD, time));
  }

  private void publishCondition(ConditionState.Transition change) {
    boolean activated = change.severity() > 0;
    boolean refreshInstalled = nodes.space.refresh.isInstalled();
    boolean allowServerWide = nodes.options.allowEvents().test(Optional.empty());
    boolean hasTargets = nodes.space.hasEventTargets(ancestors, nodes.options, allowServerWide);
    if (!hasTargets && !refreshInstalled) {
      return;
    }

    String condition = conditionPrefix + Nodes.segment(change.key());
    NodeId conditionId = nodes.id(condition);
    if (!hasTargets && !activated) {
      nodes.space.refresh.remove(conditionId);
      return;
    }

    // Table 13 identifies the outgoing clear by its code. Do not carry
    // attributes over to a synthetic clear or a communication failure.
    var xml = change.attributes();
    String nativeCode = null;
    String nativeSeverity = null;
    QualifierDataType qualifier = null;
    if (xml != null) {
      nativeCode = xml.attribute("nativeCode");
      nativeSeverity = xml.attribute("nativeSeverity");
      String rawQualifier = xml.attribute("qualifier");
      if ("HIGH".equals(rawQualifier)) {
        qualifier = QualifierDataType.High;
      } else if ("LOW".equals(rawQualifier)) {
        qualifier = QualifierDataType.Low;
      }
    }

    MTSeverityDataType mtSeverity =
        switch (change.severity()) {
          case 1000 -> MTSeverityDataType.Fault;
          case 500 -> MTSeverityDataType.Warning;
          default -> MTSeverityDataType.Normal;
        };

    UShort severity = EventNodes.severityUShort(change.severity());
    UShort lastSeverity = EventNodes.severityUShort(change.previousSeverity());

    // Amendment 1 §9.4.1.1 identifies the measured item in DataItemId. SourceNode is still
    // the condition itself, including when the source is a forward reference.
    var notification =
        new ConditionRefresh.Notification(
            conditionId,
            eventTypeId,
            EventNodes.nextEventId(),
            sourceId,
            sourceName,
            new DateTime(change.time()),
            DateTime.now(),
            localizedText(change.text()),
            severity,
            condition,
            classId,
            classNameText,
            subClassIds,
            subClassNames,
            activated,
            change.quality().isGood(),
            change.quality(),
            lastSeverity,
            device,
            dataItemId,
            mtTypeName,
            mtSubTypeName,
            mtSeverity,
            nativeCode,
            nativeSeverity,
            qualifier,
            ancestorSet,
            nodes.options);

    if (refreshInstalled) {
      if (activated) {
        nodes.space.refresh.retain(notification);
      } else {
        nodes.space.refresh.remove(conditionId);
      }
    }

    if (!hasTargets) {
      return;
    }

    try {
      var event = nodes.space.eventNodes.conditionEvent(notification);
      nodes.space.publish(event, ancestors, nodes.options, allowServerWide);
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(Events.class)
          .warn("Unable to publish MTConditionEventType for {}", conditionId, e);
    }
  }

  private static LocalizedText localizedText(String text) {
    return "".equals(text) ? EventNodes.EMPTY_TEXT : LocalizedText.english(text);
  }
}
