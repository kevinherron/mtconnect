package com.kevinherron.mtconnect;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.xml.namespace.QName;

/**
 * A read-only view of the source element, including extension attributes and subtrees. The model
 * preserves mixed content and namespace bindings. Serialization can change formatting, attribute
 * order and CDATA boundaries.
 */
public record XmlElement(
    QName name,
    Map<QName, String> attributes,
    Map<String, String> namespaces,
    List<String> textSegments,
    List<XmlElement> children) {
  private static final QName ATTR_DATA_ITEM_ID = new QName("dataItemId");
  private static final QName ATTR_SEQUENCE = new QName("sequence");
  private static final QName ATTR_TIMESTAMP = new QName("timestamp");
  private static final QName ATTR_NAME = new QName("name");
  private static final QName ATTR_SUB_TYPE = new QName("subType");
  private static final QName ATTR_TYPE = new QName("type");
  private static final QName ATTR_CATEGORY = new QName("category");
  private static final QName ATTR_ID = new QName("id");
  private static final QName ATTR_UUID = new QName("uuid");
  private static final QName ATTR_COMPONENT_ID = new QName("componentId");
  private static final QName ATTR_COMPONENT = new QName("component");
  private static final QName ATTR_COMPOSITION_ID = new QName("compositionId");
  private static final QName ATTR_REPRESENTATION = new QName("representation");
  private static final QName ATTR_UNITS = new QName("units");
  private static final QName ATTR_NATIVE_UNITS = new QName("nativeUnits");
  private static final QName ATTR_COORDINATE_SYSTEM = new QName("coordinateSystem");
  private static final QName ATTR_COORDINATE_SYSTEM_ID_REF = new QName("coordinateSystemIdRef");
  private static final QName ATTR_SIGNIFICANT_DIGITS = new QName("significantDigits");
  private static final QName ATTR_SAMPLE_RATE = new QName("sampleRate");
  private static final QName ATTR_SAMPLE_COUNT = new QName("sampleCount");
  private static final QName ATTR_DISCRETE = new QName("discrete");
  private static final QName ATTR_STATISTIC = new QName("statistic");
  private static final QName ATTR_DURATION = new QName("duration");
  private static final QName ATTR_RESET_TRIGGERED = new QName("resetTriggered");
  private static final QName ATTR_QUALITY = new QName("quality");
  private static final QName ATTR_IS_UNAVAILABLE = new QName("isUnavailable");
  private static final QName ATTR_ASSET_ID = new QName("assetId");
  private static final QName ATTR_ASSET_TYPE = new QName("assetType");
  private static final QName ATTR_REMOVED = new QName("removed");
  private static final QName ATTR_HASH = new QName("hash");
  private static final QName ATTR_DEVICE_UUID = new QName("deviceUuid");
  private static final QName ATTR_CONDITION_ID = new QName("conditionId");
  private static final QName ATTR_NATIVE_CODE = new QName("nativeCode");
  private static final QName ATTR_NATIVE_SEVERITY = new QName("nativeSeverity");
  private static final QName ATTR_QUALIFIER = new QName("qualifier");
  private static final QName ATTR_KEY = new QName("key");
  private static final QName ATTR_COUNT = new QName("count");
  private static final QName ATTR_CREATION_TIME = new QName("creationTime");
  private static final QName ATTR_SENDER = new QName("sender");
  private static final QName ATTR_INSTANCE_ID = new QName("instanceId");
  private static final QName ATTR_VERSION = new QName("version");
  private static final QName ATTR_DEVICE_MODEL_CHANGE_TIME = new QName("deviceModelChangeTime");
  private static final QName ATTR_BUFFER_SIZE = new QName("bufferSize");
  private static final QName ATTR_ASSET_BUFFER_SIZE = new QName("assetBufferSize");
  private static final QName ATTR_ASSET_COUNT = new QName("assetCount");
  private static final QName ATTR_FIRST_SEQUENCE = new QName("firstSequence");
  private static final QName ATTR_LAST_SEQUENCE = new QName("lastSequence");
  private static final QName ATTR_NEXT_SEQUENCE = new QName("nextSequence");
  private static final QName ATTR_TEST_INDICATOR = new QName("testIndicator");
  private static final QName ATTR_VALIDATION = new QName("validation");
  private static final QName ATTR_ERROR_CODE = new QName("errorCode");
  private static final QName ATTR_ID_REF = new QName("idRef");
  private static final QName ATTR_CODE = new QName("code");
  private static final QName ATTR_MINIMUM = new QName("minimum");
  private static final QName ATTR_MAXIMUM = new QName("maximum");
  private static final QName ATTR_NOMINAL = new QName("nominal");
  private static final QName ATTR_SOURCE = new QName("source");
  private static final QName ATTR_ITEM_ID = new QName("itemId");
  private static final QName ATTR_IDENTIFIER = new QName("identifier");
  private static final QName ATTR_VALUE = new QName("value");

  public XmlElement {
    attributes = Map.copyOf(attributes);
    namespaces = Map.copyOf(namespaces);
    children = List.copyOf(children);
    textSegments = List.copyOf(textSegments);
    if (textSegments.size() != children.size() + 1) {
      throw new IllegalArgumentException("Expected text before, between and after children");
    }
  }

  static QName unqualified(String localName) {
    if (localName == null) {
      return new QName(null);
    }
    return switch (localName) {
      case "dataItemId" -> ATTR_DATA_ITEM_ID;
      case "sequence" -> ATTR_SEQUENCE;
      case "timestamp" -> ATTR_TIMESTAMP;
      case "name" -> ATTR_NAME;
      case "subType" -> ATTR_SUB_TYPE;
      case "type" -> ATTR_TYPE;
      case "category" -> ATTR_CATEGORY;
      case "id" -> ATTR_ID;
      case "uuid" -> ATTR_UUID;
      case "componentId" -> ATTR_COMPONENT_ID;
      case "component" -> ATTR_COMPONENT;
      case "compositionId" -> ATTR_COMPOSITION_ID;
      case "representation" -> ATTR_REPRESENTATION;
      case "units" -> ATTR_UNITS;
      case "nativeUnits" -> ATTR_NATIVE_UNITS;
      case "coordinateSystem" -> ATTR_COORDINATE_SYSTEM;
      case "coordinateSystemIdRef" -> ATTR_COORDINATE_SYSTEM_ID_REF;
      case "significantDigits" -> ATTR_SIGNIFICANT_DIGITS;
      case "sampleRate" -> ATTR_SAMPLE_RATE;
      case "sampleCount" -> ATTR_SAMPLE_COUNT;
      case "discrete" -> ATTR_DISCRETE;
      case "statistic" -> ATTR_STATISTIC;
      case "duration" -> ATTR_DURATION;
      case "resetTriggered" -> ATTR_RESET_TRIGGERED;
      case "quality" -> ATTR_QUALITY;
      case "isUnavailable" -> ATTR_IS_UNAVAILABLE;
      case "assetId" -> ATTR_ASSET_ID;
      case "assetType" -> ATTR_ASSET_TYPE;
      case "removed" -> ATTR_REMOVED;
      case "hash" -> ATTR_HASH;
      case "deviceUuid" -> ATTR_DEVICE_UUID;
      case "conditionId" -> ATTR_CONDITION_ID;
      case "nativeCode" -> ATTR_NATIVE_CODE;
      case "nativeSeverity" -> ATTR_NATIVE_SEVERITY;
      case "qualifier" -> ATTR_QUALIFIER;
      case "key" -> ATTR_KEY;
      case "count" -> ATTR_COUNT;
      case "creationTime" -> ATTR_CREATION_TIME;
      case "sender" -> ATTR_SENDER;
      case "instanceId" -> ATTR_INSTANCE_ID;
      case "version" -> ATTR_VERSION;
      case "deviceModelChangeTime" -> ATTR_DEVICE_MODEL_CHANGE_TIME;
      case "bufferSize" -> ATTR_BUFFER_SIZE;
      case "assetBufferSize" -> ATTR_ASSET_BUFFER_SIZE;
      case "assetCount" -> ATTR_ASSET_COUNT;
      case "firstSequence" -> ATTR_FIRST_SEQUENCE;
      case "lastSequence" -> ATTR_LAST_SEQUENCE;
      case "nextSequence" -> ATTR_NEXT_SEQUENCE;
      case "testIndicator" -> ATTR_TEST_INDICATOR;
      case "validation" -> ATTR_VALIDATION;
      case "errorCode" -> ATTR_ERROR_CODE;
      case "idRef" -> ATTR_ID_REF;
      case "code" -> ATTR_CODE;
      case "minimum" -> ATTR_MINIMUM;
      case "maximum" -> ATTR_MAXIMUM;
      case "nominal" -> ATTR_NOMINAL;
      case "source" -> ATTR_SOURCE;
      case "itemId" -> ATTR_ITEM_ID;
      case "identifier" -> ATTR_IDENTIFIER;
      case "value" -> ATTR_VALUE;
      default -> new QName(localName);
    };
  }

  /** Concatenate direct character data, excluding text inside child elements. */
  public String text() {
    int count = textSegments.size();
    if (count == 1) {
      return textSegments.get(0);
    }

    int totalLength = 0;
    String single = null;
    for (int i = 0; i < count; i++) {
      String segment = textSegments.get(i);
      int len = segment.length();
      if (len > 0) {
        totalLength += len;
        single = (single == null) ? segment : "";
      }
    }
    if (totalLength == 0) {
      return "";
    }
    if (!single.isEmpty()) {
      return single;
    }

    var result = new StringBuilder(totalLength);
    for (int i = 0; i < count; i++) {
      result.append(textSegments.get(i));
    }
    return result.toString();
  }

  /** Serializes a self-contained subtree with the namespace bindings in scope at this element. */
  public String toXml() {
    int initialCapacity = children.isEmpty() ? 128 : Math.min(4096, 256 + children.size() * 256);
    var out = new StringBuilder(initialCapacity);
    write(out, Map.of());
    return out.toString();
  }

  private void write(StringBuilder out, Map<String, String> inherited) {
    String prefix = name.getPrefix();
    String localPart = name.getLocalPart();

    out.append('<');
    if (!prefix.isEmpty()) {
      out.append(prefix).append(':');
    }
    out.append(localPart);

    if (!namespaces.isEmpty() && namespaces != inherited) {
      for (var ns : namespaces.entrySet()) {
        String nsPrefix = ns.getKey();
        String uri = ns.getValue();
        if (!uri.equals(inherited.get(nsPrefix))) {
          out.append(" xmlns");
          if (!nsPrefix.isEmpty()) {
            out.append(':').append(nsPrefix);
          }
          out.append("=\"");
          appendAttributeValue(out, uri);
          out.append('"');
        }
      }
    }

    for (var entry : attributes.entrySet()) {
      QName attr = entry.getKey();
      out.append(' ');
      String attrPrefix = attr.getPrefix();
      if (!attrPrefix.isEmpty()) {
        out.append(attrPrefix).append(':');
      }
      out.append(attr.getLocalPart()).append("=\"");
      appendAttributeValue(out, entry.getValue());
      out.append('"');
    }

    out.append('>');

    String firstText = textSegments.get(0);
    if (!firstText.isEmpty()) {
      appendText(out, firstText);
    }
    for (int i = 0; i < children.size(); i++) {
      children.get(i).write(out, namespaces);
      String segment = textSegments.get(i + 1);
      if (!segment.isEmpty()) {
        appendText(out, segment);
      }
    }

    out.append("</");
    if (!prefix.isEmpty()) {
      out.append(prefix).append(':');
    }
    out.append(localPart).append('>');
  }

  private static void appendAttributeValue(StringBuilder out, String value) {
    int start = 0;
    int length = value.length();
    for (int i = 0; i < length; i++) {
      String escaped =
          switch (value.charAt(i)) {
            case '&' -> "&amp;";
            case '<' -> "&lt;";
            case '>' -> "&gt;";
            case '"' -> "&quot;";
            case '\r' -> "&#xD;";
            case '\n' -> "&#xA;";
            case '\t' -> "&#x9;";
            default -> null;
          };
      if (escaped != null) {
        if (i > start) {
          out.append(value, start, i);
        }
        out.append(escaped);
        start = i + 1;
      }
    }
    if (start == 0) {
      out.append(value);
    } else if (start < length) {
      out.append(value, start, length);
    }
  }

  private static void appendText(StringBuilder out, String value) {
    int start = 0;
    int length = value.length();
    for (int i = 0; i < length; i++) {
      String escaped =
          switch (value.charAt(i)) {
            case '&' -> "&amp;";
            case '<' -> "&lt;";
            case '>' -> "&gt;";
            case '\r' -> "&#xD;";
            default -> null;
          };
      if (escaped != null) {
        if (i > start) {
          out.append(value, start, i);
        }
        out.append(escaped);
        start = i + 1;
      }
    }
    if (start == 0) {
      out.append(value);
    } else if (start < length) {
      out.append(value, start, length);
    }
  }

  public String localName() {
    return name.getLocalPart();
  }

  /** Returns the value of an unqualified attribute or null if absent. */
  public String attribute(String localName) {
    return attributes.get(unqualified(localName));
  }

  /**
   * Select direct children by local name across all namespaces. Check {@link #name()} for the URI.
   */
  public List<XmlElement> children(String localName) {
    XmlElement first = null;
    List<XmlElement> result = null;
    for (int i = 0; i < children.size(); i++) {
      XmlElement child = children.get(i);
      if (child.localName().equals(localName)) {
        if (first == null) {
          first = child;
        } else {
          if (result == null) {
            result = new ArrayList<>();
            result.add(first);
          }
          result.add(child);
        }
      }
    }
    if (result != null) {
      return Collections.unmodifiableList(result);
    }
    return first != null ? List.of(first) : List.of();
  }

  /** Return the first direct child with this local name in any namespace. */
  public Optional<XmlElement> child(String localName) {
    for (int i = 0; i < children.size(); i++) {
      XmlElement child = children.get(i);
      if (child.localName().equals(localName)) {
        return Optional.of(child);
      }
    }
    return Optional.empty();
  }

  // A vendor-defined component can contain standard device metadata. Its own namespace
  // need not be the namespace of its Description, Source or other MTConnect child.
  Optional<XmlElement> deviceChild(String localName) {
    for (int i = 0; i < children.size(); i++) {
      XmlElement child = children.get(i);
      if (child.localName().equals(localName)
          && MtConnectXml.isNamespace(child.name.getNamespaceURI(), "MTConnectDevices")) {
        return Optional.of(child);
      }
    }
    return Optional.empty();
  }

  boolean flag(String localName) {
    String value = attribute(localName);
    return "true".equals(value) || "1".equals(value);
  }

  // A vendor element named e.g. "Header" must not mask an MTConnect header.
  Optional<XmlElement> standardChild(String namespace, String localName) {
    for (int i = 0; i < children.size(); i++) {
      XmlElement child = children.get(i);
      if (child.name.getLocalPart().equals(localName)
          && child.name.getNamespaceURI().equals(namespace)) {
        return Optional.of(child);
      }
    }
    return Optional.empty();
  }

  String required(String attribute) throws MtConnectParseException {
    String value = attribute(attribute);
    if (value == null || value.isBlank()) {
      throw new MtConnectParseException("Missing " + attribute + " on " + name);
    }
    return value;
  }
}
