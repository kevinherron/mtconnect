package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.DataSet;
import com.kevinherron.mtconnect.Observation;
import com.kevinherron.mtconnect.XmlElement;
import com.kevinherron.opcua.mtconnect.model.types.AssetEventDataType;
import com.kevinherron.opcua.mtconnect.model.types.MessageDataType;
import com.kevinherron.opcua.mtconnect.model.types.ThreeSpaceSampleDataType;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;

/** One probe declaration. The agent mirror serializes observation and asset updates. */
final class Reading {
  private static final DataValue BAD_NO_DATA = new DataValue(StatusCodes.Bad_NoData);
  private static final StatusCode BAD_OUT_OF_RANGE = new StatusCode(StatusCodes.Bad_OutOfRange);
  private static final StatusCode UNCERTAIN_SUBSTITUTE =
      new StatusCode(StatusCodes.Uncertain_SubstituteValue);

  private record CachedEntry(XmlElement element, String xml) {}

  private record SubstituteConstraint(String label, UInteger value) {}

  final UaNode node;
  private final Nodes nodes;
  private final DataItem item;
  private final Kind kind;
  private final String category;
  private final boolean timeSeries;
  private final boolean int32;
  private final boolean discrete;
  private final String defaultSampleRate;
  private final SubstituteConstraint substituteConstraint;
  private final Map<String, Integer> vocabulary;
  private final Map<String, Integer> reasons;
  private final DataSet dataSet;
  private final Events events;
  private final UaVariableNode text;
  private final UaVariableNode reset;
  private final UaVariableNode duration;
  private final UaVariableNode sampleRate;
  private Map<String, CachedEntry> entryXmlCache;
  private boolean durationMissing;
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
    this.nodes = nodes;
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
    category = item.category();
    timeSeries = "TIME_SERIES".equals(item.representation());
    int32 =
        kind == Kind.NUMBER
            && switch (item.type()) {
              case "LINE_NUMBER", "BLOCK_COUNT", "PART_COUNT" -> true;
              default -> false;
            };
    discrete = item.discrete();
    defaultSampleRate = timeSeries ? item.element().attribute("sampleRate") : null;
    dataSet = kind == Kind.SET ? new DataSet() : null;
    vocabulary = model.enumeration(classId);
    substituteConstraint = kind == Kind.ENUM ? findSubstituteConstraint(item, vocabulary) : null;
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
            case NUMBER -> int32 ? NodeIds.Int32 : NodeIds.Double;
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
      var enumProperties = model.enumProperties(classId);
      nodes.propertyDataValue(
          node, Nodes.ENUM_STRINGS, NodeIds.LocalizedText, true, enumProperties.enumStrings());
      nodes.propertyDataValue(
          node, Nodes.ENUM_VALUES, NodeIds.EnumValueType, true, enumProperties.enumValues());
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
        timeSeries ? nodes.property(node, model.name("SampleRate"), NodeIds.Double, null) : null;
    duration =
        (item.element().attribute("statistic") != null || timeSeries)
            ? nodes.property(node, model.name("Duration"), NodeIds.Duration, null)
            : null;
    events =
        (kind == Kind.MESSAGE || kind == Kind.CONDITION)
            ? new Events(nodes, node, item, hierarchy, deviceName, classId, subclassId)
            : null;
  }

  boolean isAsset() {
    return kind == Kind.ASSET;
  }

  private static SubstituteConstraint findSubstituteConstraint(
      DataItem item, Map<String, Integer> vocabulary) {
    var constraints = item.constraints();
    if (constraints.isEmpty()) {
      return null;
    }
    var values = Metadata.elements(constraints.get(), "Value");
    if (values.size() != 1) {
      return null;
    }
    String label = values.get(0).text().strip();
    Integer field = vocabulary.get(label);
    return field == null ? null : new SubstituteConstraint(label, uint(field));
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
    bad(fallbackStatus, null, DateTime.now());
  }

  // OPC 30070-1, Figure 21. A single constrained state is static. Where there is no
  // observation, report its provenance without inventing a source timestamp.
  private boolean substituteConstraint() {
    if (substituteConstraint == null) {
      return false;
    }
    var serverTime = DateTime.now();
    text.setValue(value(substituteConstraint.label(), null, UNCERTAIN_SUBSTITUTE, serverTime));
    ((UaVariableNode) node)
        .setValue(value(substituteConstraint.value(), null, UNCERTAIN_SUBSTITUTE, serverTime));
    return true;
  }

  private void bad(long status, DateTime time, DateTime serverTime) {
    var value = new DataValue(Variant.NULL_VALUE, new StatusCode(status), time, serverTime);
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
      durationMissing = false;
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
    if (entryXmlCache != null) {
      entryXmlCache.clear();
    }
  }

  void accept(Observation observation, boolean snapshot, DateTime serverTime) {
    received = true;
    unresolvedAssetQuality = null;
    var time = new DateTime(observation.timestamp());
    if (!category.equals(observation.category())) {
      bad(StatusCodes.Bad_TypeMismatch, time, serverTime);
      return;
    }
    if (kind == Kind.CONDITION) {
      events.condition(observation, time);
      return;
    }
    if (observation.unavailable()) {
      bad(StatusCodes.Bad_NotConnected, time, serverTime);
      return;
    }
    try {
      var status = quality(observation, time, serverTime);
      if (duration != null) {
        String seconds = observation.element().attribute("duration");
        if (seconds == null) {
          if (!durationMissing) {
            duration.setValue(BAD_NO_DATA);
            durationMissing = true;
          }
        } else {
          duration.setValue(value(Double.parseDouble(seconds) * 1000.0, time, status, serverTime));
          durationMissing = false;
        }
      }
      if (timeSeries) {
        series(observation, time, status, serverTime);
        return;
      }

      Object value;
      switch (kind) {
        case NUMBER, SAMPLE -> value = number(observation.value());
        case VECTOR -> value = vector(observation.numbers());
        case MESSAGE ->
            value =
                new MessageDataType(
                    observation.element().attribute("nativeCode"), observation.value());
        case ASSET -> {
          String assetType = observation.element().attribute("assetType");
          if (assetType == null || assetType.isBlank()) {
            // Native MTConnect permits omitting the mandatory Table 56 field.
            // Resolve it from the inventory, even when the asset arrives after the stream.
            unresolvedAssetQuality = status;
            if (status.isGood()) {
              status = StatusCode.UNCERTAIN;
            }
            assetType = "";
          }
          value = new AssetEventDataType(observation.value().strip(), assetType);
        }
        case SET -> value = entries(observation, snapshot);
        case ENUM -> {
          String raw = observation.value();
          text.setValue(value(raw, time, status, serverTime));
          Integer field = vocabulary.get(raw.strip());
          value = field == null ? null : uint(field);
        }
        default -> value = observation.value();
      }
      ((UaVariableNode) node)
          .setValue(value(value, time, value == null ? BAD_OUT_OF_RANGE : status, serverTime));
      if (kind == Kind.MESSAGE) {
        events.message(observation);
      }
    } catch (IllegalArgumentException | DateTimeException e) {
      bad(StatusCodes.Bad_DecodingError, time, serverTime);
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
        variable.setValue(
            value(resolved, current.sourceTime(), unresolvedAssetQuality, DateTime.now()));
        unresolvedAssetQuality = null;
      }
    }
  }

  private Number number(String raw) {
    String stripped = raw.strip();
    if (int32) {
      return Integer.valueOf(stripped);
    }
    return switch (stripped) {
      case "INF" -> Double.POSITIVE_INFINITY;
      case "-INF" -> Double.NEGATIVE_INFINITY;
      default -> Double.valueOf(stripped);
    };
  }

  private StatusCode quality(Observation observation, DateTime time, DateTime serverTime) {
    String quality = observation.quality();
    long code;
    if (quality == null) {
      code = 0L;
    } else {
      code =
          switch (quality) {
            case "INVALID" -> StatusCodes.Bad_SensorFailure;
            case "UNVERIFIABLE", "QUESTIONABLE" -> StatusCode.UNCERTAIN.getValue();
            default -> 0L;
          };
    }
    if (reset != null) {
      String triggered = observation.element().attribute("resetTriggered");
      if (triggered != null) {
        Integer reason = reasons.get(triggered);
        reset.setValue(
            value(reason, time, reason == null ? BAD_OUT_OF_RANGE : StatusCode.GOOD, serverTime));
        code |= 1L << 14;
      }
    }
    return code == 0L ? StatusCode.GOOD : new StatusCode(code);
  }

  private static DataValue value(
      Object raw, DateTime time, StatusCode status, DateTime serverTime) {
    return new DataValue(new Variant(raw), status, time, serverTime);
  }

  private String entries(Observation observation, boolean snapshot) {
    dataSet.apply(observation, snapshot || discrete);
    Map<String, Observation.Entry> current = dataSet.entries();
    if (current.isEmpty()) {
      if (entryXmlCache != null) {
        entryXmlCache.clear();
      }
      return "<Entries></Entries>";
    }
    if (entryXmlCache == null) {
      entryXmlCache = new HashMap<>();
    }
    int size = current.size();
    String[] fragments = new String[size];
    int totalLength = "<Entries></Entries>".length();
    int i = 0;
    for (var entry : current.entrySet()) {
      String key = entry.getKey();
      XmlElement element = entry.getValue().element();
      CachedEntry cached = entryXmlCache.get(key);
      String xml;
      if (cached != null && cached.element() == element) {
        xml = cached.xml();
      } else {
        xml = element.toXml();
        entryXmlCache.put(key, new CachedEntry(element, xml));
      }
      fragments[i++] = xml;
      totalLength += xml.length();
    }
    if (entryXmlCache.size() > size) {
      entryXmlCache.keySet().retainAll(current.keySet());
    }
    StringBuilder xml = new StringBuilder(totalLength);
    xml.append("<Entries>");
    for (String fragment : fragments) {
      xml.append(fragment);
    }
    return xml.append("</Entries>").toString();
  }

  private static ThreeSpaceSampleDataType vector(double[] xyz) {
    if (xyz.length > 3) {
      throw new IllegalArgumentException("Too many coordinates");
    }
    return new ThreeSpaceSampleDataType(
        xyz[0], xyz.length > 1 ? xyz[1] : Double.NaN, xyz.length > 2 ? xyz[2] : Double.NaN);
  }

  private void series(
      Observation observation, DateTime time, StatusCode status, DateTime serverTime) {
    if (kind != Kind.SAMPLE) {
      throw new IllegalArgumentException("Expected a scalar sample");
    }

    var points = observation.timeSeries(item);
    // §8.5 permits a different rate per observation. Publish the effective
    // frequency before the first point, including when only the stream supplies it.
    String rate = observation.element().attribute("sampleRate");
    double hz = Double.parseDouble(rate != null ? rate : defaultSampleRate);
    sampleRate.setValue(value(hz, time, status, serverTime));
    if (points.isEmpty()) {
      return;
    }
    var variable = (UaVariableNode) node;
    if (!nodes.space.hasZeroIntervalItems(node.getNodeId()) && !Nodes.hasExternalObservers(node)) {
      var last = points.get(points.size() - 1);
      variable.setValue(value(last.value(), new DateTime(last.timestamp()), status, serverTime));
      return;
    }
    for (int i = 0, size = points.size(); i < size; i++) {
      var point = points.get(i);
      variable.setValue(value(point.value(), new DateTime(point.timestamp()), status, serverTime));
    }
  }
}
