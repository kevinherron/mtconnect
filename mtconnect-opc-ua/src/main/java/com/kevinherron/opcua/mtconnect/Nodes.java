package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;

import com.kevinherron.opcua.mtconnect.MtConnectBinding.AgentOptions;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.UaNodeManager;
import org.eclipse.milo.opcua.sdk.server.nodes.AttributeObserver;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;

/** A replaceable set of nodes with explicitly owned references, including cross-namespace edges. */
final class Nodes implements UaNodeContext {
  static final QualifiedName ENGINEERING_UNITS = new QualifiedName(0, "EngineeringUnits");
  static final QualifiedName EU_RANGE = new QualifiedName(0, "EURange");
  static final QualifiedName ENUM_STRINGS = new QualifiedName(0, "EnumStrings");
  static final QualifiedName ENUM_VALUES = new QualifiedName(0, "EnumValues");

  private static final DataValue WAITING_FOR_INITIAL_DATA =
      new DataValue(StatusCodes.Bad_WaitingForInitialData);
  private static final UByte CURRENT_READ = AccessLevel.toValue(AccessLevel.CurrentRead);
  private static final UByte EVENT_NOTIFIER_NONE = ubyte(0);
  private static final UByte EVENT_NOTIFIER_SUBSCRIBE = ubyte(1);
  private static final ExpandedNodeId PROPERTY_TYPE_EXPANDED = NodeIds.PropertyType.expanded();
  private static final ExpandedNodeId FOLDER_TYPE_EXPANDED = NodeIds.FolderType.expanded();
  private static final ExpandedNodeId BASE_OBJECT_TYPE_EXPANDED = NodeIds.BaseObjectType.expanded();
  private static final ExpandedNodeId BASE_DATA_VARIABLE_TYPE_EXPANDED =
      NodeIds.BaseDataVariableType.expanded();

  final InstanceSpace space;
  final CompanionModel model;
  final AgentOptions options;
  private volatile Set<NodeId> ids = new HashSet<>();
  private volatile List<Reference> links = new ArrayList<>();
  private volatile Map<NodeId, NodeId> typeDefinitions = new HashMap<>();
  private List<UaNode> staged = new ArrayList<>();
  private volatile UaNodeManager manager;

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

  boolean isLive() {
    return manager == space.getNodeManager();
  }

  static boolean hasExternalObservers(UaNode node) {
    return node instanceof ObservedVariableNode observed && observed.hasExternalObservers();
  }

  @Override
  public OpcUaServer getServer() {
    return space.getNodeContext().getServer();
  }

  @Override
  public UaNodeManager getNodeManager() {
    UaNodeManager current = manager;
    if (current == null) {
      current = new UaNodeManager();
      manager = current;
    }
    return current;
  }

  static String segment(String text) {
    if (text.length() <= 512 && isSafeSegment(text)) {
      return text;
    }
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

  private static boolean isSafeSegment(String text) {
    for (int i = 0, len = text.length(); i < len; i++) {
      char c = text.charAt(i);
      boolean safe =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '_'
              || c == '-'
              || c == '*';
      if (!safe) {
        return false;
      }
    }
    return true;
  }

  NodeId id(String path) {
    return new NodeId(space.getNamespaceIndex(), path);
  }

  QualifiedName local(String text) {
    return space.localName(text);
  }

  UaObjectNode folder(NodeId parent, String path, QualifiedName name) {
    var node = object(path, name, NodeIds.FolderType, false);
    link(parent, NodeIds.Organizes, node.getNodeId());
    return node;
  }

  UaObjectNode object(String path, QualifiedName name, NodeId type, boolean notifier) {
    NodeId nodeId = id(path);
    var node =
        new UaObjectNode(
            this,
            nodeId,
            name,
            space.english(name.getName()),
            LocalizedText.NULL_VALUE,
            UInteger.MIN,
            UInteger.MIN,
            notifier ? EVENT_NOTIFIER_SUBSCRIBE : EVENT_NOTIFIER_NONE);
    staged.add(node);
    register(node, type);
    return node;
  }

  UaVariableNode variable(
      String path, QualifiedName name, NodeId type, NodeId dataType, boolean array) {
    return variable(path, name, type, dataType, array, WAITING_FOR_INITIAL_DATA);
  }

  UaVariableNode variable(
      String path,
      QualifiedName name,
      NodeId type,
      NodeId dataType,
      boolean array,
      DataValue initialValue) {
    NodeId nodeId = id(path);
    var node =
        new ObservedVariableNode(
            this,
            nodeId,
            name,
            space.english(name.getName()),
            initialValue,
            dataType,
            array ? 1 : -1,
            array ? new UInteger[] {UInteger.MIN} : null);
    staged.add(node);
    register(node, type);
    return node;
  }

  /** Retain the live object node and its host filters when identity, type, and attributes match. */
  UaObjectNode retainObject(
      Nodes previous, String path, QualifiedName name, NodeId type, boolean notifier) {
    if (previous == null) {
      return null;
    }
    Set<NodeId> prevIds = previous.ids;
    Map<NodeId, NodeId> prevTypes = previous.typeDefinitions;
    UaNodeManager prevManager = previous.manager;
    if (prevManager == null) {
      return null;
    }
    NodeId id = id(path);
    UByte expectedNotifier = notifier ? EVENT_NOTIFIER_SUBSCRIBE : EVENT_NOTIFIER_NONE;
    if (!prevIds.contains(id)
        || !type.equals(prevTypes.get(id))
        || !(prevManager.get(id) instanceof UaObjectNode object)
        || !object.getBrowseName().equals(name)
        || !object.getEventNotifier().equals(expectedNotifier)) {
      return null;
    }
    if (!ids.add(id)) {
      throw new IllegalArgumentException("Duplicate MTConnect ID: " + id);
    }
    typeDefinitions.put(id, type);
    links.add(new Reference(id, NodeIds.HasTypeDefinition, expandType(type), true));
    return object;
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
    if (previous == null) {
      return null;
    }
    Set<NodeId> prevIds = previous.ids;
    Map<NodeId, NodeId> prevTypes = previous.typeDefinitions;
    UaNodeManager prevManager = previous.manager;
    if (prevManager == null) {
      return null;
    }
    NodeId id = id(path);
    if (!prevIds.contains(id)
        || !type.equals(prevTypes.get(id))
        || !(prevManager.get(id) instanceof UaVariableNode variable)
        || !variable.getBrowseName().equals(name)
        || !variable.getDataType().equals(dataType)
        || variable.getValueRank() != (array ? 1 : -1)) {
      return null;
    }
    if (!ids.add(id)) {
      throw new IllegalArgumentException("Duplicate MTConnect ID: " + id);
    }
    typeDefinitions.put(id, type);
    links.add(new Reference(id, NodeIds.HasTypeDefinition, expandType(type), true));
    return variable;
  }

  boolean contains(NodeId id) {
    return ids.contains(id);
  }

  UaNode existing(NodeId id) {
    Set<NodeId> currentIds = ids;
    UaNodeManager currentManager = manager;
    if (currentManager == null || !currentIds.contains(id)) {
      return null;
    }
    return currentManager.get(id);
  }

  void forEachVariable(Consumer<UaVariableNode> action) {
    UaNodeManager current = manager;
    if (current == null) {
      return;
    }
    Set<NodeId> currentIds = ids;
    for (var id : currentIds) {
      if (current.get(id) instanceof UaVariableNode variable) {
        action.accept(variable);
      }
    }
  }

  UaVariableNode property(UaNode parent, QualifiedName name, NodeId dataType, Object value) {
    return propertyDataValue(
        parent,
        name,
        dataType,
        value != null && value.getClass().isArray(),
        value == null ? WAITING_FOR_INITIAL_DATA : new DataValue(new Variant(value)));
  }

  UaVariableNode propertyDataValue(
      UaNode parent, QualifiedName name, NodeId dataType, boolean array, DataValue value) {
    String path = parent.getNodeId().getIdentifier() + "/property/" + segment(name.getName());
    var property = variable(path, name, NodeIds.PropertyType, dataType, array, value);
    link(parent.getNodeId(), NodeIds.HasProperty, property.getNodeId());
    return property;
  }

  private static ExpandedNodeId expandType(NodeId type) {
    if (type.equals(NodeIds.PropertyType)) {
      return PROPERTY_TYPE_EXPANDED;
    }
    if (type.equals(NodeIds.FolderType)) {
      return FOLDER_TYPE_EXPANDED;
    }
    if (type.equals(NodeIds.BaseObjectType)) {
      return BASE_OBJECT_TYPE_EXPANDED;
    }
    if (type.equals(NodeIds.BaseDataVariableType)) {
      return BASE_DATA_VARIABLE_TYPE_EXPANDED;
    }
    return type.expanded();
  }

  private void register(UaNode node, NodeId type) {
    NodeId nodeId = node.getNodeId();
    if (!ids.add(nodeId)) {
      throw new IllegalArgumentException("Duplicate MTConnect ID: " + nodeId);
    }
    typeDefinitions.put(nodeId, type);
    links.add(new Reference(nodeId, NodeIds.HasTypeDefinition, expandType(type), true));
    options.initialize().accept(node);
  }

  void link(NodeId source, NodeId type, NodeId target) {
    links.add(new Reference(source, type, target.expanded(), true));
  }

  private void addLink(UaNodeManager target, Reference link) {
    // OPC UA Part 3 §7.5: servers are not required to maintain inverse HasTypeDefinition edges.
    if (link.getReferenceTypeId().equals(NodeIds.HasTypeDefinition)) {
      target.addReference(link);
    } else {
      target.addReferences(link, getNamespaceTable());
    }
  }

  private void removeLink(UaNodeManager target, Reference link) {
    if (link.getReferenceTypeId().equals(NodeIds.HasTypeDefinition)) {
      target.removeReference(link);
    } else {
      target.removeReferences(link, getNamespaceTable());
    }
  }

  /** Build off-line, replace nodes by stable ID, then retire only the previous graph's edges. */
  void install(Nodes previous) {
    var live = space.getNodeManager();
    UaNodeManager staging = manager;
    List<UaNode> stagedNodes = staged;
    staged = List.of();
    manager = live;
    for (int i = 0; i < stagedNodes.size(); i++) {
      live.addNode(stagedNodes.get(i));
    }
    if (staging != null && staging != live) {
      for (var node : staging.getNodes()) {
        live.addNode(node);
      }
    }
    List<Reference> currentLinks = links;
    Set<NodeId> currentIds = ids;
    if (previous == null) {
      for (int i = 0; i < currentLinks.size(); i++) {
        addLink(live, currentLinks.get(i));
      }
    } else {
      List<Reference> prevLinksList = previous.links;
      Set<NodeId> prevIds = previous.ids;
      Map<NodeId, NodeId> prevTypes = previous.typeDefinitions;
      if (currentLinks.equals(prevLinksList) && currentIds.equals(prevIds)) {
        // A value-only inventory refresh need not remove and reinsert every reference in Milo.
        // Publish final references before releasing previous so concurrent readers see snapshots.
        links = prevLinksList;
        ids = prevIds;
        typeDefinitions = prevTypes;
        previous.release();
      } else {
        var prevLinks = new HashSet<>(prevLinksList);
        var nextLinks = new HashSet<Reference>(currentLinks.size());
        for (int i = 0; i < currentLinks.size(); i++) {
          Reference link = currentLinks.get(i);
          if (nextLinks.add(link) && !prevLinks.contains(link)) {
            addLink(live, link);
          }
        }
        previous.retire(currentIds, nextLinks);
      }
    }
    if (space.hasSubscribedItems()) {
      // Replacements with static property values have no subsequent stream notification.
      for (int i = 0; i < stagedNodes.size(); i++) {
        UaNode node = stagedNodes.get(i);
        // A formerly scalar extension can become an Object at the same NodeId.
        if (!(node instanceof UaVariableNode variable)
            || variable.getValue().statusCode().value() != StatusCodes.Bad_WaitingForInitialData) {
          space.changed(node.getNodeId());
        }
      }
    }
  }

  void remove() {
    retire(Set.of(), Set.of());
  }

  private void retire(Set<NodeId> retainedNodes, Set<Reference> retainedLinks) {
    UaNodeManager current = manager;
    List<Reference> currentLinks = links;
    Set<NodeId> currentIds = ids;
    if (current != null) {
      for (int i = 0; i < currentLinks.size(); i++) {
        Reference link = currentLinks.get(i);
        if (!retainedLinks.contains(link)) {
          removeLink(current, link);
        }
      }
      boolean notify = space.hasSubscribedItems();
      for (NodeId id : currentIds) {
        if (!retainedNodes.contains(id)) {
          current.removeNode(id);
          if (notify) {
            space.changed(id);
          }
        }
      }
    }
    release();
  }

  private void release() {
    // Retained nodes still use this group as their node context.
    ids = Set.of();
    links = List.of();
    typeDefinitions = Map.of();
    staged = List.of();
  }

  static final class ObservedVariableNode extends UaVariableNode {
    private final Nodes owner;
    private List<AttributeObserver> trackedObservers;
    private volatile int externalObservers;

    ObservedVariableNode(
        Nodes owner,
        NodeId nodeId,
        QualifiedName browseName,
        LocalizedText displayName,
        DataValue value,
        NodeId dataType,
        int valueRank,
        UInteger[] arrayDimensions) {
      super(
          owner,
          nodeId,
          browseName,
          displayName,
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          value,
          dataType,
          valueRank,
          arrayDimensions,
          CURRENT_READ,
          CURRENT_READ,
          0.0,
          false);
      this.owner = owner;
    }

    @Override
    public synchronized void addAttributeObserver(AttributeObserver observer) {
      super.addAttributeObserver(observer);
      if (trackedObservers == null) {
        trackedObservers = new ArrayList<>(1);
      }
      trackedObservers.add(observer);
      externalObservers = trackedObservers.size();
    }

    @Override
    public synchronized void removeAttributeObserver(AttributeObserver observer) {
      super.removeAttributeObserver(observer);
      if (trackedObservers != null && trackedObservers.remove(observer)) {
        externalObservers = trackedObservers.size();
        if (trackedObservers.isEmpty()) {
          trackedObservers = null;
        }
      }
    }

    boolean hasExternalObservers() {
      return externalObservers > 0;
    }

    @Override
    public void setAttribute(AttributeId attributeId, Object value) {
      super.setAttribute(attributeId, value);
      if (attributeId == AttributeId.Value && owner.isLive() && owner.space.hasSubscribedItems()) {
        owner.space.changed(this);
      }
    }
  }
}
