package com.kevinherron.opcua.mtconnect;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;

/** Index the actual loaded model. In particular several classes share one enumeration. */
final class CompanionModel {
  record EnumProperties(DataValue enumStrings, DataValue enumValues) {}

  final AssetModel assets;
  private final InstanceSpace instances;
  private final MtConnectNamespace namespace;
  // Dynamic types and namespace indexes have server lifetime. Bound the total
  // allocated by repeated probe changes, independently of the per-document limit.
  private static final int MAX_VENDOR_NAMESPACES = 1024;
  private static final int MAX_EXTENSION_TYPES = 16384;
  private final Map<String, UShort> vendors = new ConcurrentHashMap<>();
  private final Map<String, UShort> assetNamespaceIndexes = new ConcurrentHashMap<>();
  private final Map<String, QualifiedName> names = new ConcurrentHashMap<>();
  private final Map<String, NodeId> extensionIds = new ConcurrentHashMap<>();
  private final Map<NodeId, EnumProperties> enumProperties = new ConcurrentHashMap<>();
  private int assetNamespaces;
  private int extensions;
  private final Map<String, NodeId> ids = new HashMap<>();
  private final Map<NodeId, NodeId> parents = new HashMap<>();
  private final Map<NodeId, Map<String, Integer>> enumerations = new HashMap<>();

  CompanionModel(InstanceSpace instances, MtConnectNamespace namespace) {
    this.instances = instances;
    this.namespace = namespace;
    assets = new AssetModel(new Nodes(instances, this));

    var manager = namespace.getNodeManager();
    for (UaNode node : manager.getNodes()) {
      if (node.getNodeClass().name().endsWith("Type")) {
        NodeId id = node.getNodeId();
        ids.put(node.getBrowseName().getName(), id);
        for (Reference reference : manager.getReferences(id)) {
          if (!reference.isForward() && reference.getReferenceTypeId().equals(NodeIds.HasSubtype)) {
            parents.put(id, target(reference));
          }
        }
      }
      if (node instanceof UaDataTypeNode type
          && type.getDataTypeDefinition() instanceof EnumDefinition definition) {
        var fields = new LinkedHashMap<String, Integer>();
        var members =
            Objects.requireNonNull(
                definition.getFields(), () -> "Missing enum fields for " + type.getBrowseName());
        for (var field : members) {
          fields.put(field.getName(), Math.toIntExact(field.getValue()));
        }
        enumerations.put(type.getNodeId(), fields);
      }
    }

    // Follow the shared EnumStrings property back to its DataType. The numeric
    // values need not be contiguous (InterfaceStateDataType skips 3).
    for (NodeId id : ids.values()) {
      if (isA(id, "MTControlledVocabEventClassType")) {
        manager.getReferences(id).stream()
            .filter(r -> r.isForward() && r.getReferenceTypeId().equals(NodeIds.HasProperty))
            .map(this::target)
            .flatMap(property -> manager.getReferences(property).stream())
            .filter(r -> !r.isForward() && r.getReferenceTypeId().equals(NodeIds.HasProperty))
            .map(this::target)
            .filter(other -> manager.get(other) instanceof UaDataTypeNode)
            .map(enumerations::get)
            .filter(Objects::nonNull)
            .findFirst()
            .ifPresent(fields -> enumerations.put(id, fields));
      }
    }
  }

  private NodeId target(Reference reference) {
    return reference
        .getTargetNodeId()
        .toNodeId(instances.getNodeContext().getNamespaceTable())
        .orElseThrow();
  }

  UShort vendorIndex(String uri) {
    UShort existing = vendors.get(uri);
    if (existing != null) {
      return existing;
    }
    synchronized (this) {
      existing = vendors.get(uri);
      if (existing != null) {
        return existing;
      }
      if (vendors.size() >= MAX_VENDOR_NAMESPACES) {
        throw new IllegalArgumentException("Vendor namespace limit exceeded");
      }
      UShort index = instances.getNodeContext().getNamespaceTable().add(uri);
      vendors.put(uri, index);
      return index;
    }
  }

  // Arbitrary embedded documents must not exhaust the namespace budget for device models.
  UShort assetIndex(String uri) {
    UShort cached = assetNamespaceIndexes.get(uri);
    if (cached != null) {
      return cached;
    }
    synchronized (this) {
      cached = assetNamespaceIndexes.get(uri);
      if (cached != null) {
        return cached;
      }
      var table = instances.getNodeContext().getNamespaceTable();
      UShort existing = table.getIndex(uri);
      if (existing != null) {
        assetNamespaceIndexes.put(uri, existing);
        return existing;
      }
      if (assetNamespaces >= 256 || uri.length() > 512) {
        return null;
      }
      assetNamespaces++;
      UShort index = table.add(uri);
      assetNamespaceIndexes.put(uri, index);
      return index;
    }
  }

  QualifiedName name(String text) {
    QualifiedName cached = names.get(text);
    if (cached != null) {
      return cached;
    }
    return names.computeIfAbsent(
        text, key -> new QualifiedName(namespace.getNamespaceIndex(), key));
  }

  NodeId id(String name) {
    return Objects.requireNonNull(ids.get(name), name);
  }

  Map<String, Integer> enumeration(NodeId id) {
    return enumerations.getOrDefault(id, Map.of());
  }

  EnumProperties enumProperties(NodeId id) {
    EnumProperties cached = enumProperties.get(id);
    if (cached != null) {
      return cached;
    }
    return enumProperties.computeIfAbsent(id, this::buildEnumProperties);
  }

  private EnumProperties buildEnumProperties(NodeId id) {
    Map<String, Integer> vocabulary = enumeration(id);
    if (vocabulary.isEmpty()) {
      throw new NoSuchElementException("Missing enumeration for " + id);
    }
    int max = Integer.MIN_VALUE;
    for (int value : vocabulary.values()) {
      if (value > max) {
        max = value;
      }
    }
    LocalizedText[] labels = new LocalizedText[max + 1];
    Arrays.fill(labels, LocalizedText.NULL_VALUE);
    EnumValueType[] values = new EnumValueType[vocabulary.size()];
    int i = 0;
    for (var entry : vocabulary.entrySet()) {
      LocalizedText label = LocalizedText.english(entry.getKey());
      int index = entry.getValue();
      labels[index] = label;
      values[i++] = new EnumValueType((long) index, label, LocalizedText.NULL_VALUE);
    }
    return new EnumProperties(
        new DataValue(new Variant(labels)), new DataValue(new Variant(values)));
  }

  boolean isA(NodeId type, String ancestor) {
    NodeId ancestorId = id(ancestor);
    for (var parent = type; parent != null; parent = parents.get(parent)) {
      if (parent.equals(ancestorId)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A vendor class must never borrow the identifier of a standard class with the same local name.
   */
  NodeId resolve(String name, String base, String vendor) {
    if (vendor == null) {
      NodeId standard = ids.get(name);
      if (standard != null && !standard.equals(id(base)) && isA(standard, base)) {
        return standard;
      }
    }

    String key =
        base + "/" + Nodes.segment(Objects.toString(vendor, "")) + "/" + Nodes.segment(name);
    NodeId existing = extensionIds.get(key);
    if (existing != null) {
      return existing;
    }

    synchronized (this) {
      existing = extensionIds.get(key);
      if (existing != null) {
        return existing;
      }
      var id = new NodeId(instances.getNamespaceIndex(), "type/" + key);
      var manager = instances.getNodeManager();
      if (!manager.containsNode(id)) {
        if (extensions >= MAX_EXTENSION_TYPES) {
          throw new IllegalArgumentException("Extension type limit exceeded");
        }
        var ns = vendor == null ? instances.getNamespaceIndex() : vendorIndex(vendor);
        var node =
            new UaObjectTypeNode(
                instances.getNodeContext(),
                id,
                new QualifiedName(ns, name),
                LocalizedText.english(name),
                LocalizedText.NULL_VALUE,
                UInteger.MIN,
                UInteger.MIN,
                false);
        manager.addNode(node);
        extensions++;
        node.addReference(new Reference(id, NodeIds.HasSubtype, id(base).expanded(), false));
      }
      extensionIds.put(key, id);
      return id;
    }
  }
}
