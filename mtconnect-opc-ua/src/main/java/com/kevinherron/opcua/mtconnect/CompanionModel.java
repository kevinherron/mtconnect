package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;

/** Index the actual loaded model. In particular several classes share one enumeration. */
final class CompanionModel {
  final AssetModel assets;
  private final InstanceSpace instances;
  private final MtConnectNamespace namespace;
  // Dynamic types and namespace indexes have server lifetime. Bound the total
  // allocated by repeated probe changes, independently of the per-document limit.
  private static final int MAX_VENDOR_NAMESPACES = 1024;
  private static final int MAX_EXTENSION_TYPES = 16384;
  private final Map<String, UShort> vendors = new HashMap<>();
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

  synchronized UShort vendorIndex(String uri) {
    return vendors.computeIfAbsent(
        uri,
        key -> {
          if (vendors.size() >= MAX_VENDOR_NAMESPACES) {
            throw new IllegalArgumentException("Vendor namespace limit exceeded");
          }
          return instances.getNodeContext().getNamespaceTable().add(key);
        });
  }

  // Arbitrary embedded documents must not exhaust the namespace budget for device models.
  synchronized UShort assetIndex(String uri) {
    var table = instances.getNodeContext().getNamespaceTable();
    UShort existing = table.getIndex(uri);
    if (existing != null) {
      return existing;
    }
    if (assetNamespaces >= 256 || uri.length() > 512) {
      return null;
    }
    assetNamespaces++;
    return table.add(uri);
  }

  QualifiedName name(String text) {
    return new QualifiedName(namespace.getNamespaceIndex(), text);
  }

  NodeId id(String name) {
    return Objects.requireNonNull(ids.get(name), name);
  }

  Map<String, Integer> enumeration(NodeId id) {
    return enumerations.getOrDefault(id, Map.of());
  }

  boolean isA(NodeId type, String ancestor) {
    for (var parent = type; parent != null; parent = parents.get(parent)) {
      if (parent.equals(id(ancestor))) {
        return true;
      }
    }
    return false;
  }

  /**
   * A vendor class must never borrow the identifier of a standard class with the same local name.
   */
  synchronized NodeId resolve(String name, String base, String vendor) {
    if (vendor == null
        && ids.containsKey(name)
        && isA(ids.get(name), base)
        && !ids.get(name).equals(id(base))) {
      return id(name);
    }

    String key =
        base + "/" + Nodes.segment(Objects.toString(vendor, "")) + "/" + Nodes.segment(name);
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
              uint(0),
              uint(0),
              false);
      manager.addNode(node);
      extensions++;
      node.addReference(new Reference(id, NodeIds.HasSubtype, id(base).expanded(), false));
    }
    return id;
  }
}
