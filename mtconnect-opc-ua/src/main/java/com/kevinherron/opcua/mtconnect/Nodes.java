package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.kevinherron.opcua.mtconnect.MtConnectBinding.AgentOptions;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.UaNodeManager;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode.UaObjectNodeBuilder;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode.UaVariableNodeBuilder;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;

/** A replaceable set of nodes with explicitly owned references, including cross-namespace edges. */
final class Nodes implements UaNodeContext {
  final InstanceSpace space;
  final CompanionModel model;
  final AgentOptions options;
  private Set<NodeId> ids = new HashSet<>();
  private List<Reference> links = new ArrayList<>();
  private volatile UaNodeManager manager = new UaNodeManager();

  Nodes(InstanceSpace space, CompanionModel model) {
    this(space, model, AgentOptions.DEFAULT);
  }

  Nodes(InstanceSpace space, CompanionModel model, AgentOptions options) {
    this.space = space;
    this.model = model;
    this.options = options;
  }

  Nodes newGroup() {
    return new Nodes(space, model, options);
  }

  @Override
  public OpcUaServer getServer() {
    return space.getNodeContext().getServer();
  }

  @Override
  public UaNodeManager getNodeManager() {
    return manager;
  }

  static String segment(String text) {
    String segment = URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    if (segment.length() <= 512) {
      return segment;
    }
    // CDATA can identify an alarm when there is no native code. Keep its NodeId
    // within the OPC UA String limit. URLEncoder escapes literal '~' as %7E.
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return "~" + HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  NodeId id(String path) {
    return new NodeId(space.getNamespaceIndex(), path);
  }

  QualifiedName local(String text) {
    return new QualifiedName(space.getNamespaceIndex(), text);
  }

  UaObjectNode folder(NodeId parent, String path, QualifiedName name) {
    var node = object(path, name, NodeIds.FolderType, false);
    link(parent, NodeIds.Organizes, node.getNodeId());
    return node;
  }

  UaObjectNode object(String path, QualifiedName name, NodeId type, boolean notifier) {
    var node =
        new UaObjectNodeBuilder(this)
            .setNodeId(id(path))
            .setBrowseName(name)
            .setDisplayName(LocalizedText.english(name.getName()))
            .setTypeDefinition(type)
            .setEventNotifier(ubyte(notifier ? 1 : 0))
            .buildAndAdd();
    register(node);
    return node;
  }

  UaVariableNode variable(
      String path, QualifiedName name, NodeId type, NodeId dataType, boolean array) {
    var builder =
        new UaVariableNodeBuilder(this)
            .setNodeId(id(path))
            .setBrowseName(name)
            .setDisplayName(LocalizedText.english(name.getName()))
            .setTypeDefinition(type)
            .setDataType(dataType)
            .setValue(new DataValue(StatusCodes.Bad_WaitingForInitialData));
    if (array) {
      builder.setValueRank(1).setArrayDimensions(new UInteger[] {uint(0)});
    }
    var node = builder.setMinimumSamplingInterval(0.0).buildAndAdd();
    node.addAttributeObserver(
        (variable, attribute, value) -> {
          if (attribute == AttributeId.Value && manager == space.getNodeManager()) {
            space.changed(variable.getNodeId());
          }
        });
    register(node);
    return node;
  }

  /**
   * Retain the live node and its host filters. Its value must only change after staging succeeds.
   */
  UaVariableNode retainVariable(
      Nodes previous,
      String path,
      QualifiedName name,
      NodeId type,
      NodeId dataType,
      boolean array) {
    NodeId id = id(path);
    if (previous == null
        || !previous.ids.contains(id)
        || !(previous.manager.get(id) instanceof UaVariableNode variable)
        || !variable.getBrowseName().equals(name)
        || !variable.getDataType().equals(dataType)
        || variable.getValueRank() != (array ? 1 : -1)) {
      return null;
    }
    var definition = new Reference(id, NodeIds.HasTypeDefinition, type.expanded(), true);
    if (!previous.manager.getReferences(id).contains(definition)) {
      return null;
    }
    if (!ids.add(id)) {
      throw new IllegalArgumentException("Duplicate MTConnect ID: " + id);
    }
    links.add(definition);
    return variable;
  }

  void forEachVariable(Consumer<UaVariableNode> action) {
    for (var id : ids) {
      if (manager.get(id) instanceof UaVariableNode variable) {
        action.accept(variable);
      }
    }
  }

  UaVariableNode property(UaNode parent, QualifiedName name, NodeId dataType, Object value) {
    String path = parent.getNodeId().getIdentifier() + "/property/" + segment(name.getName());
    var property =
        variable(
            path,
            name,
            NodeIds.PropertyType,
            dataType,
            value != null && value.getClass().isArray());
    if (value != null) {
      property.setValue(new DataValue(new Variant(value)));
    }
    link(parent.getNodeId(), NodeIds.HasProperty, property.getNodeId());
    return property;
  }

  private void register(UaNode node) {
    if (!ids.add(node.getNodeId())) {
      throw new IllegalArgumentException("Duplicate MTConnect ID: " + node.getNodeId());
    }
    options.initialize().accept(node);
    // The Milo builders install HasTypeDefinition automatically.
    manager.getReferences(node.getNodeId()).stream()
        .filter(r -> r.isForward() && r.getReferenceTypeId().equals(NodeIds.HasTypeDefinition))
        .forEach(links::add);
  }

  void link(NodeId source, NodeId type, NodeId target) {
    links.add(new Reference(source, type, target.expanded(), true));
  }

  /** Build off-line, replace nodes by stable ID, then retire only the previous graph's edges. */
  void install(Nodes previous) {
    var live = space.getNodeManager();
    var staged = manager.getNodes();
    manager = live;
    staged.forEach(live::addNode);
    if (previous != null && links.equals(previous.links) && ids.equals(previous.ids)) {
      // A value-only inventory refresh need not remove and reinsert every reference in Milo.
      links = previous.links;
      ids = previous.ids;
      previous.release();
    } else {
      for (var link : links) {
        live.addReferences(link, getNamespaceTable());
      }
      if (previous != null) {
        previous.retire(ids);
      }
    }
    // Replacements with static property values have no subsequent stream notification.
    for (var node : staged) {
      // A formerly scalar extension can become an Object at the same NodeId.
      if (!(node instanceof UaVariableNode variable)
          || variable.getValue().statusCode().value() != StatusCodes.Bad_WaitingForInitialData) {
        space.changed(node.getNodeId());
      }
    }
  }

  void remove() {
    retire(Set.of());
  }

  private void retire(Set<NodeId> retained) {
    for (var link : links) {
      manager.removeReferences(link, getNamespaceTable());
    }
    for (NodeId id : ids) {
      if (!retained.contains(id)) {
        manager.removeNode(id);
        space.changed(id);
      }
    }
    release();
  }

  private void release() {
    // Retained variables still use this group as their node context.
    ids = Set.of();
    links = List.of();
  }
}
