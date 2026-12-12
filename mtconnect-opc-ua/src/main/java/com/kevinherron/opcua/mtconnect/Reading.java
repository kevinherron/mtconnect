package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.DataSet;
import com.kevinherron.mtconnect.Observation;
import com.kevinherron.opcua.mtconnect.model.types.AssetEventDataType;
import com.kevinherron.opcua.mtconnect.model.types.MessageDataType;
import com.kevinherron.opcua.mtconnect.model.types.ThreeSpaceSampleDataType;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;

/** One probe declaration. The agent mirror serializes observation and asset updates. */
final class Reading {
  final UaNode node;
  private final DataItem item;
  private final Kind kind;
  private final Map<String, Integer> vocabulary;
  private final Map<String, Integer> reasons;
  private final DataSet dataSet;
  private final Events events;
  private final UaVariableNode text;
  private final UaVariableNode reset;
  private final UaVariableNode duration;
  private final UaVariableNode sampleRate;
  private boolean received;
  private StatusCode unresolvedAssetQuality;

  private enum Kind {
    SAMPLE("MTSampleType"),
    VECTOR("MTThreeSpaceSampleType"),
    NUMBER("MTNumericEventType"),
    ENUM("MTControlledVocabEventType"),
    TEXT("MTStringEventType"),
    ASSET("MTAssetEventType"),
    MESSAGE("MTMessageType"),
    CONDITION("MTConditionType"),
    SET("MTStringEventType");

    final String type;

    Kind(String type) {
      this.type = type;
    }

    static Kind of(DataItem item, CompanionModel model, NodeId classId) {
      if (item.category().equals("CONDITION")) {
        return CONDITION;
      }
      if (item.representation().equals("DATA_SET") || item.representation().equals("TABLE")) {
        return SET;
      }
      if (item.category().equals("SAMPLE")) {
        if (Metadata.vector(item)) {
          return VECTOR;
        }
        return SAMPLE;
      }
      if (item.type().equals("MESSAGE")) {
        return MESSAGE;
      }
      if (item.type().equals("ASSET_CHANGED")
          || item.type().equals("ASSET_REMOVED")
          || item.type().equals("ASSET_ADDED")) {
        return ASSET;
      }
      if (model.isA(classId, "MTNumericEventClassType")) {
        return NUMBER;
      }
      if (model.isA(classId, "MTControlledVocabEventClassType")) {
        return ENUM;
      }
      return TEXT;
    }
  }

  Reading(
      Nodes nodes,
      String path,
      String name,
      DataItem item,
      List<NodeId> hierarchy,
      String deviceName) {
    this.item = item;
    var model = nodes.model;
    var classId =
        model.resolve(
            Names.className(item.type()),
            "MTDataItemClassType",
            Names.vendor(item.element(), item.type()));
    var subclassId =
        item.subType() == null
            ? null
            : model.resolve(
                Names.subclassName(item.subType()),
                "MTDataItemSubClassType",
                Names.vendor(item.element(), item.subType()));
    kind = Kind.of(item, model, classId);
    dataSet = kind == Kind.SET ? new DataSet() : null;
    vocabulary = model.enumeration(classId);
    reasons = model.enumeration(model.id("MTResetTriggerType"));
    var type = model.id(kind.type);
    if (kind == Kind.CONDITION) {
      node = nodes.object(path, nodes.local(name), type, true);
    } else {
      NodeId dataType =
          switch (kind) {
            case ASSET -> model.id("AssetEventDataType");
            case MESSAGE -> model.id("MessageDataType");
            case VECTOR -> model.id("ThreeSpaceSampleDataType");
            case SAMPLE -> NodeIds.Double;
            case NUMBER ->
                switch (item.type()) {
                  case "LINE_NUMBER", "BLOCK_COUNT", "PART_COUNT" -> NodeIds.Int32;
                  default -> NodeIds.Double;
                };
            case ENUM -> NodeIds.UInt32;
            default -> NodeIds.String;
          };
      node = nodes.variable(path, nodes.local(name), type, dataType, false);
    }

    new Metadata(nodes, node).item(item);
    nodes.link(node.getNodeId(), model.id("HasMTClassType"), classId);
    if (subclassId != null) {
      nodes.link(node.getNodeId(), model.id("HasMTSubClassType"), subclassId);
    }

    if (kind == Kind.ENUM) {
      // The NodeSet derives from MultiStateDiscreteType. The prose and earlier
      // examples also use MultiStateValueDiscreteType. Provide both standard views.
      int size = vocabulary.values().stream().mapToInt(Integer::intValue).max().orElseThrow() + 1;
      LocalizedText[] labels = new LocalizedText[size];
      Arrays.fill(labels, LocalizedText.NULL_VALUE);
      vocabulary.forEach((label, index) -> labels[index] = LocalizedText.english(label));
      nodes.property(node, new QualifiedName(0, "EnumStrings"), NodeIds.LocalizedText, labels);
      var values =
          vocabulary.entrySet().stream()
              .map(
                  e ->
                      new EnumValueType(
                          e.getValue().longValue(),
                          LocalizedText.english(e.getKey()),
                          LocalizedText.NULL_VALUE))
              .toArray(EnumValueType[]::new);
      nodes.property(node, new QualifiedName(0, "EnumValues"), NodeIds.EnumValueType, values);
      text = nodes.property(node, model.name("ValueAsText"), NodeIds.String, null);
    } else {
      text = null;
    }
    reset =
        switch (kind) {
          case NUMBER, SAMPLE, VECTOR ->
              nodes.property(
                  node, model.name("ResetTriggeredReason"), model.id("MTResetTriggerType"), null);
          default -> null;
        };
    sampleRate =
        item.representation().equals("TIME_SERIES")
            ? nodes.property(node, model.name("SampleRate"), NodeIds.Double, null)
            : null;
    duration =
        (item.element().attribute("statistic") != null
                || item.representation().equals("TIME_SERIES"))
            ? nodes.property(node, model.name("Duration"), NodeIds.Duration, null)
            : null;
    events =
        (kind == Kind.MESSAGE || kind == Kind.CONDITION)
            ? new Events(nodes, node, item, hierarchy, deviceName, classId, subclassId)
            : null;
  }

  void beginSnapshot() {
    received = false;
    if (events != null) {
      events.beginSnapshot();
    }
  }

  void retireConditions() {
    if (kind == Kind.CONDITION) {
      events.disable(new StatusCode(StatusCodes.Bad_NodeIdUnknown), Instant.now());
    }
  }

  void endSnapshot(Instant created) {
    if (!received) {
      missing(StatusCodes.Bad_WaitingForInitialData);
    } else if (events != null) {
      events.endSnapshot(created);
    }
  }

  void disconnected() {
    missing(StatusCodes.Bad_NoCommunication);
  }

  private void missing(long fallbackStatus) {
    if (kind == Kind.ENUM && substituteConstraint()) {
      return;
    }
    bad(fallbackStatus, null);
  }

  // OPC 30070-1, Figure 21. A single constrained state is static. Where there is no
  // observation, report its provenance without inventing a source timestamp.
  private boolean substituteConstraint() {
    var values = item.constraints().map(c -> Metadata.elements(c, "Value")).orElse(List.of());
    if (values.size() != 1) {
      return false;
    }

    String label = values.get(0).text().strip();
    Integer field = vocabulary.get(label);
    if (field == null) {
      return false;
    }
    var status = new StatusCode(StatusCodes.Uncertain_SubstituteValue);
    text.setValue(value(label, null, status));
    ((UaVariableNode) node).setValue(value(uint(field), null, status));
    return true;
  }

  private void bad(long status, DateTime time) {
    var value = new DataValue(Variant.NULL_VALUE, new StatusCode(status), time, DateTime.now());
    if (node instanceof UaVariableNode variable) {
      variable.setValue(value);
    }
    if (text != null) {
      text.setValue(value);
    }
    if (sampleRate != null) {
      sampleRate.setValue(value);
    }
    if (duration != null) {
      duration.setValue(value);
    }
    if (reset != null) {
      reset.setValue(value);
    }
    if (events != null) {
      events.bad(value);
    }
    unresolvedAssetQuality = null;
    if (dataSet != null) {
      dataSet.clear();
    }
  }

  void accept(Observation observation, boolean snapshot) {
    received = true;
    unresolvedAssetQuality = null;
    var time = new DateTime(observation.timestamp());
    if (!item.category().equals(observation.category())) {
      bad(StatusCodes.Bad_TypeMismatch, time);
      return;
    }
    if (kind == Kind.CONDITION) {
      events.condition(observation, time);
      return;
    }
    if (observation.unavailable()) {
      bad(StatusCodes.Bad_NotConnected, time);
      return;
    }
    try {
      var status = quality(observation);
      if (duration != null) {
        String seconds = observation.element().attribute("duration");
        duration.setValue(
            seconds == null
                ? new DataValue(StatusCodes.Bad_NoData)
                : value(Double.parseDouble(seconds) * 1000.0, time, status));
      }
      if (item.representation().equals("TIME_SERIES")) {
        series(observation, status);
        return;
      }

      String raw = observation.value();
      String assetType = observation.element().attribute("assetType");
      if (kind == Kind.ASSET && (assetType == null || assetType.isBlank())) {
        // Native MTConnect permits omitting the mandatory Table 56 field.
        // Resolve it from the inventory, even when the asset arrives after the stream.
        unresolvedAssetQuality = status;
        if (status.isGood()) {
          status = StatusCode.UNCERTAIN;
        }
        assetType = "";
      }
      Object value =
          switch (kind) {
            case NUMBER, SAMPLE -> number(raw);
            case VECTOR -> vector(observation.numbers());
            case MESSAGE -> new MessageDataType(observation.element().attribute("nativeCode"), raw);
            case ASSET -> new AssetEventDataType(raw.strip(), assetType);
            case SET -> entries(observation, snapshot);
            case ENUM -> {
              text.setValue(value(raw, time, status));
              Integer field = vocabulary.get(raw.strip());
              yield field == null ? null : uint(field);
            }
            default -> raw;
          };
      ((UaVariableNode) node)
          .setValue(
              value(
                  value,
                  time,
                  value == null ? new StatusCode(StatusCodes.Bad_OutOfRange) : status));
      if (kind == Kind.MESSAGE) {
        events.message(observation);
      }
    } catch (IllegalArgumentException | DateTimeException e) {
      bad(StatusCodes.Bad_DecodingError, time);
    }
  }

  void resolveAssetType(AssetInventory assets) {
    if (unresolvedAssetQuality == null) {
      return;
    }
    var variable = (UaVariableNode) node;
    var current = variable.getValue();
    if (current.value().value() instanceof AssetEventDataType event) {
      String type = assets.typeOf(event.getAssetId());
      if (type != null) {
        var resolved = new AssetEventDataType(event.getAssetId(), type);
        variable.setValue(value(resolved, current.sourceTime(), unresolvedAssetQuality));
        unresolvedAssetQuality = null;
      }
    }
  }

  private Number number(String raw) {
    if (((UaVariableNode) node).getDataType().equals(NodeIds.Int32)) {
      return Integer.valueOf(raw.strip());
    }
    return switch (raw.strip()) {
      case "INF" -> Double.POSITIVE_INFINITY;
      case "-INF" -> Double.NEGATIVE_INFINITY;
      default -> Double.valueOf(raw.strip());
    };
  }

  private StatusCode quality(Observation observation) {
    long code =
        switch (Objects.toString(observation.quality(), "")) {
          case "INVALID" -> StatusCodes.Bad_SensorFailure;
          case "UNVERIFIABLE", "QUESTIONABLE" -> StatusCode.UNCERTAIN.getValue();
          default -> 0L;
        };
    String triggered = observation.element().attribute("resetTriggered");
    if (triggered != null && reset != null) {
      Integer reason = reasons.get(triggered);
      reset.setValue(
          value(
              reason,
              new DateTime(observation.timestamp()),
              reason == null ? new StatusCode(StatusCodes.Bad_OutOfRange) : StatusCode.GOOD));
      code |= 1L << 14;
    }
    return new StatusCode(code);
  }

  private static DataValue value(Object raw, DateTime time, StatusCode status) {
    return new DataValue(new Variant(raw), status, time, DateTime.now());
  }

  private String entries(Observation observation, boolean snapshot) {
    dataSet.apply(observation, snapshot || item.discrete());
    StringBuilder xml = new StringBuilder("<Entries>");
    dataSet.entries().values().forEach(row -> xml.append(row.element().toXml()));
    return xml.append("</Entries>").toString();
  }

  private static ThreeSpaceSampleDataType vector(double[] xyz) {
    if (xyz.length > 3) {
      throw new IllegalArgumentException("Too many coordinates");
    }
    return new ThreeSpaceSampleDataType(
        xyz[0], xyz.length > 1 ? xyz[1] : Double.NaN, xyz.length > 2 ? xyz[2] : Double.NaN);
  }

  private void series(Observation observation, StatusCode status) {
    if (kind != Kind.SAMPLE) {
      throw new IllegalArgumentException("Expected a scalar sample");
    }

    var points = observation.timeSeries(item);
    // §8.5 permits a different rate per observation. Publish the effective
    // frequency before the first point, including when only the stream supplies it.
    String rate = observation.element().attribute("sampleRate");
    double hz = Double.parseDouble(rate != null ? rate : item.element().attribute("sampleRate"));
    sampleRate.setValue(value(hz, new DateTime(observation.timestamp()), status));
    for (var point : points) {
      var time = new DateTime(point.timestamp());
      ((UaVariableNode) node).setValue(value(point.value(), time, status));
    }
  }
}
