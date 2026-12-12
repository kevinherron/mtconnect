package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.AssetValue.*;
import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.Asset;
import com.kevinherron.mtconnect.XmlElement;
import com.kevinherron.opcua.mtconnect.AssetModel.Field;
import com.kevinherron.opcua.mtconnect.AssetModel.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.xml.namespace.QName;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;

/** Stage a single asset. No mutation of a retained Variable until the entire inventory is ready. */
final class AssetGraph {
  private static final int MAX_DEPTH = 24;
  private static final int MAX_NODES = 4096;
  private static final int MAX_TEXT = 65536;
  private static final int MAX_PATH = 3950; // Leave space for metadata NodeIds.
  private static final String[] GENERIC_KEYS = {
    "id", "itemId", "key", "name", "identifier", "assetId"
  };

  private final Nodes nodes;
  private final Nodes previous;
  private final AssetModel model;
  private final String namespace;
  private final DateTime timestamp;
  private final DateTime serverTime;
  private final boolean sameTimestamp;
  private final List<Runnable> changes;
  private final int limit;
  private int count;
  private boolean truncated;

  AssetGraph(
      Nodes nodes,
      Nodes previous,
      String namespace,
      Asset asset,
      DateTime serverTime,
      boolean sameTimestamp,
      List<Runnable> changes,
      int available) {
    this.nodes = nodes;
    this.previous = previous;
    this.model = nodes.model.assets;
    this.namespace = namespace;
    this.timestamp = new DateTime(asset.timestamp());
    this.serverTime = serverTime;
    this.sameTimestamp = sameTimestamp;
    this.changes = changes;
    limit = Math.min(MAX_NODES, available);
  }

  int size() {
    return count;
  }

  void build(Asset asset, String path, NodeId folder) {
    XmlElement root = asset.element();
    Type type = standard(root) ? model.asset(asset.type()) : model.base;
    String label = asset.type() + "[" + asset.id() + "]";
    QualifiedName browse = name(root.name(), label);
    var object = nodes.retainObject(previous, path, browse, type.id, false);
    if (object == null) {
      object = nodes.object(path, browse, type.id, false);
    }
    nodes.link(folder, NodeIds.Organizes, object.getNodeId());
    property(path, "AssetId", TEXT, asset.id());
    property(path, "AssetType", TEXT, asset.type());
    property(path, "Timestamp", TIME, timestamp);
    if (asset.deviceUuid() != null) {
      property(path, "DeviceUuid", TEXT, asset.deviceUuid());
    }
    attributes(path, root, type, true);
    content(path, root, type, true, 0);
    if (truncated) {
      property(path, "StructureTruncated", FLAG, true);
    }
    property(path, "Xml", TEXT, root.toXml());
    // Consumers use Hash to detect that a modification has finished.
    if (asset.hash() != null) {
      property(path, "Hash", TEXT, asset.hash());
    }
  }

  private boolean standard(XmlElement element) {
    return namespace.equals(element.name().getNamespaceURI());
  }

  private QualifiedName name(QName name, String label) {
    String uri = name.getNamespaceURI();
    boolean attr = label.startsWith("@");
    if (attr ? uri.isEmpty() : uri.equals(namespace)) {
      return nodes.local(bounded(label));
    }
    // Keep an explicit xmlns="" distinct from the surrounding MTConnect vocabulary.
    if (uri.isEmpty() || uri.equals(MtConnectBinding.NAMESPACE_URI)) {
      return nodes.local(bounded("{" + uri + "}" + label));
    }
    var index = nodes.model.assetIndex(uri);
    return index == null
        ? nodes.local(bounded("{" + segment(uri) + "}" + label))
        : new QualifiedName(index, bounded(label));
  }

  private static String bounded(String label) {
    return label.length() <= 512 ? label : segment(label);
  }

  boolean inventoryLimited() {
    return truncated && count == limit && limit < MAX_NODES;
  }

  private boolean allocate() {
    if (count >= limit) {
      truncated = true;
      return false;
    }
    count++;
    return true;
  }

  private UaVariableNode variable(
      String parent,
      String path,
      QualifiedName name,
      NodeId definition,
      AssetValue kind,
      Object raw,
      boolean semanticsChanged) {
    DataValue value = kind.decode(raw, timestamp, serverTime);
    if (semanticsChanged) {
      value = value.withStatus(new StatusCode(value.statusCode().value() | (1L << 14)));
    }
    var current =
        nodes.retainVariable(previous, path, name, definition, kind.dataType, kind.array());
    if (current == null) {
      current = nodes.variable(path, name, definition, kind.dataType, kind.array(), value);
    } else if (!sameTimestamp || !sameValue(current.getValue(), value)) {
      var retained = current;
      var update = value;
      changes.add(() -> retained.setValue(update));
    }
    nodes.link(
        nodes.id(parent),
        definition.equals(NodeIds.PropertyType) ? NodeIds.HasProperty : NodeIds.HasComponent,
        current.getNodeId());
    return current;
  }

  private static boolean sameValue(DataValue existing, DataValue next) {
    return existing != null
        && Objects.equals(existing.sourceTime(), next.sourceTime())
        && Objects.equals(existing.statusCode(), next.statusCode())
        && Objects.equals(existing.value(), next.value());
  }

  private UaVariableNode property(String path, String label, AssetValue value, Object raw) {
    return variable(
        path,
        path + "/property/" + label,
        nodes.local(label),
        NodeIds.PropertyType,
        value,
        raw,
        false);
  }

  private void attributes(String path, XmlElement element, Type type, boolean root) {
    for (var entry : element.attributes().entrySet()) {
      QName attr = entry.getKey();
      String local = attr.getLocalPart();
      boolean plain = attr.getNamespaceURI().isEmpty();
      if (root
          && plain
          && switch (local) {
            case "assetId", "timestamp", "deviceUuid", "hash" -> true;
            default -> false;
          }) {
        continue;
      }
      if (entry.getValue().length() > MAX_TEXT) {
        truncated = true;
        continue;
      }
      if (!allocate()) {
        return;
      }
      AssetValue kind = null;
      if (plain && type != null) {
        kind = type.attributes.get(local);
        if (root) {
          kind =
              switch (local) {
                case "assetType", "xml", "structureTruncated" -> null;
                default -> model.base.attributes.getOrDefault(local, kind);
              };
        }
      }
      if (kind != null) {
        property(path, type.propertyName(local), kind, entry.getValue());
      } else {
        // Do not fold the case of unknown attributes or treat v:nominal as a numeric constraint.
        String id = path + "/attribute/" + qualified(attr);
        if (id.length() > 4096) {
          truncated = true;
          continue;
        }
        variable(
            path, id, name(attr, "@" + local), NodeIds.PropertyType, TEXT, entry.getValue(), false);
      }
    }
  }

  private void content(String path, XmlElement element, Type type, boolean object, int depth) {
    if (object) {
      String text = element.text();
      if (!text.isBlank()) {
        if (text.length() > MAX_TEXT) {
          truncated = true;
        } else if (allocate()) {
          String field = "#text";
          if (type != null
              && type.textField != null
              && Metadata.elements(element, type.textField).isEmpty()) {
            field = type.textField;
          }
          variable(
              path,
              path + "/" + field,
              nodes.local(field),
              NodeIds.BaseDataVariableType,
              TEXT,
              text,
              false);
        }
      }
    }
    List<XmlElement> children = element.children();
    if (depth >= MAX_DEPTH) {
      truncated |= !children.isEmpty();
      return;
    }
    if (children.isEmpty()) {
      return;
    }
    Map<String, Integer> occurrences = children.size() > 1 ? new HashMap<>() : null;
    for (int i = 0, size = children.size(); i < size; i++) {
      XmlElement child = children.get(i);
      boolean nativeChild = standard(child);
      String local = child.localName();
      if (!object
          && "CutterStatus".equals(element.localName())
          && nativeChild
          && local.equals("Status")
          && child.attributes().isEmpty()
          && child.children().isEmpty()) {
        continue;
      }
      if (!allocate()) {
        break;
      }
      Field field = type != null && nativeChild ? type.children.get(local) : null;
      if (depth == 0 && type != model.base && nativeChild && field == null) {
        field = model.base.children.get(local);
      }
      String label = field != null ? field.name() : local;
      String part = field != null ? label : "element/" + qualified(child.name());
      String key = key(field, child);
      if (key != null && !key.isBlank()) {
        part += "/" + segment(key);
        label += "[" + key + "]";
      }
      if (occurrences != null) {
        int ordinal = occurrences.merge(part, 1, Integer::sum);
        if (ordinal > 1) {
          part += "/#" + ordinal;
          label += "[#" + ordinal + "]";
        }
      }
      if (path.length() + part.length() > MAX_PATH) {
        truncated = true;
        continue;
      }
      var browse = name(child.name(), label);
      String childPath = path + "/" + part;
      Type childType = field == null ? null : field.type();
      boolean composite = field == null ? !child.children().isEmpty() : field.value() == null;
      if (!composite && child.text().length() > MAX_TEXT) {
        truncated = true;
        continue;
      }
      if (composite) {
        NodeId objectType = childType == null ? NodeIds.BaseObjectType : childType.id;
        var node = nodes.retainObject(previous, childPath, browse, objectType, false);
        if (node == null) {
          node = nodes.object(childPath, browse, objectType, false);
        }
        nodes.link(nodes.id(path), NodeIds.HasComponent, node.getNodeId());
      } else {
        scalar(path, childPath, browse, child, field);
      }
      attributes(childPath, child, childType, false);
      if (!child.children().isEmpty() || composite) {
        content(childPath, child, childType, composite, depth + 1);
      }
    }
  }

  private String qualified(QName name) {
    String uri = name.getNamespaceURI();
    // A new version of the native schema must not renumber extension fields.
    String qualifier = uri.equals(namespace) ? "~native" : uri.isEmpty() ? "~none" : segment(uri);
    return qualifier + "/" + segment(name.getLocalPart());
  }

  private String key(Field field, XmlElement element) {
    if (field != null) {
      if (field.type() == model.measurement) {
        return element.attribute("code");
      }
      if (field.key() == null) {
        return null;
      }
      String key = element.attribute(field.key());
      if (key != null && !key.isBlank()) {
        return key;
      }
    }
    for (int i = 0; i < GENERIC_KEYS.length; i++) {
      String key = element.attribute(GENERIC_KEYS[i]);
      if (key != null && !key.isBlank()) {
        return key;
      }
    }
    return null;
  }

  private void scalar(
      String parent, String path, QualifiedName name, XmlElement element, Field field) {
    AssetValue value = field == null ? TEXT : field.value();
    NodeId definition = field == null ? NodeIds.BaseDataVariableType : field.definition();
    Object raw = value == STRINGS ? statuses(element.children()) : element.text();
    boolean changed = false;
    if (field != null
        && (field.type() == model.measurement
            || field.type() == model.life
            || value == DIMENSION)) {
      String unit = element.attribute("units");
      if (unit != null && unit.length() > MAX_TEXT) {
        truncated = true;
        unit = null;
      } else if (unit == null || unit.isBlank()) {
        unit = field.unit();
        if (field.type() == model.life) {
          unit =
              switch (Objects.toString(element.attribute("type"), "")) {
                case "MINUTES" -> "MINUTE";
                case "WEAR" -> "MILLIMETER";
                default -> null;
              };
        } else if (value == DIMENSION) {
          unit = "MILLIMETER";
        }
      }
      changed =
          analogProperty(
              path,
              Nodes.ENGINEERING_UNITS,
              UNITS,
              unit == null ? null : EngineeringUnits.forAsset(unit));
      if (field.type() == model.measurement) {
        changed |= analogProperty(path, Nodes.EU_RANGE, RANGE, range(element));
      }
    }
    variable(parent, path, name, definition, value, raw, changed);
  }

  private String[] statuses(List<XmlElement> children) {
    truncated |= children.size() > MAX_NODES;
    var statuses = new ArrayList<String>();
    for (var child : children.subList(0, Math.min(MAX_NODES, children.size()))) {
      if (standard(child) && child.localName().equals("Status")) {
        String status = child.text();
        if (status.length() > MAX_TEXT) {
          truncated = true;
        } else {
          statuses.add(status.strip());
        }
      }
    }
    return statuses.toArray(String[]::new);
  }

  private boolean analogProperty(
      String path, QualifiedName propertyName, AssetValue kind, Object value) {
    String id = path + "/property/" + propertyName.getName();
    if (value != null && allocate()) {
      variable(path, id, propertyName, NodeIds.PropertyType, kind, value, false);
    }
    if (previous == null || !previous.contains(nodes.id(path))) {
      return false;
    }
    var before = previous.existing(nodes.id(id));
    if (before instanceof UaVariableNode variable) {
      DataValue current = variable.getValue();
      if (!current.statusCode().isGood()) {
        return false;
      }
      return !Objects.equals(current.value().value(), value);
    }
    return value != null;
  }

  private static Range range(XmlElement element) {
    String min = element.attribute("minimum");
    String max = element.attribute("maximum");
    if (min != null && max != null) {
      try {
        double low = AssetValue.number(min.strip());
        double high = AssetValue.number(max.strip());
        if (low < high) {
          return new Range(low, high);
        }
      } catch (NumberFormatException ignored) {
        // Individual bounds retain their own decoding status.
      }
    }
    return null;
  }
}
