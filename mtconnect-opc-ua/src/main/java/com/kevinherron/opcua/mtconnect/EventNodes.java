package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.kevinherron.opcua.mtconnect.model.server.objects.MTConditionEventTypeNode;
import com.kevinherron.opcua.mtconnect.model.server.objects.MTMessageEventTypeNode;
import com.kevinherron.opcua.mtconnect.model.types.MTSeverityDataType;
import com.kevinherron.opcua.mtconnect.model.types.QualifierDataType;
import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.sdk.core.QualifiedProperty;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.nodes.ObjectNode;
import org.eclipse.milo.opcua.sdk.core.nodes.ObjectTypeNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableTypeNode;
import org.eclipse.milo.opcua.sdk.server.AccessContext;
import org.eclipse.milo.opcua.sdk.server.NodeManager;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.UaNodeManager;
import org.eclipse.milo.opcua.sdk.server.model.objects.RefreshEndEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.RefreshStartEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.variables.ConditionVariableTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.variables.PropertyTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.variables.TwoStateVariableTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.structured.TimeZoneDataType;
import org.eclipse.milo.opcua.stack.core.util.Namespaces;

/**
 * Ephemeral event nodes that satisfy Milo's {@code EventContentFilter} and typed Java getters
 * without registering nodes or references in {@code EventFactory}'s global node manager.
 */
final class EventNodes {
  static final UShort USHORT_ZERO = ushort(0);
  static final UShort USHORT_ONE = ushort(1);
  static final UShort USHORT_WARNING = ushort(500);
  static final UShort USHORT_FAULT = ushort(1000);

  static final LocalizedText EMPTY_TEXT = LocalizedText.english("");
  static final LocalizedText ENABLED_TEXT = LocalizedText.english("Enabled");
  static final LocalizedText DISABLED_TEXT = LocalizedText.english("Disabled");
  static final LocalizedText ACTIVE_TEXT = LocalizedText.english("Active");
  static final LocalizedText INACTIVE_TEXT = LocalizedText.english("Inactive");
  static final LocalizedText REFRESH_START_TEXT = LocalizedText.english("RefreshStart");
  static final LocalizedText REFRESH_END_TEXT = LocalizedText.english("RefreshEnd");

  private static final Integer SCALAR = -1;
  private static final Integer ONE_DIM = 1;

  private static final DataValue NULL_VALUE = new DataValue(Variant.NULL_VALUE);
  private static final DataValue TRUE_VALUE = new DataValue(new Variant(Boolean.TRUE));
  private static final DataValue FALSE_VALUE = new DataValue(new Variant(Boolean.FALSE));
  private static final DataValue BRANCH_ID_VALUE = new DataValue(new Variant(NodeId.NULL_VALUE));
  private static final DataValue SERVER_NODE_VALUE = new DataValue(new Variant(NodeIds.Server));
  private static final DataValue SERVER_NAME_VALUE = new DataValue(new Variant("Server"));
  private static final DataValue REFRESH_START_TYPE_VALUE =
      new DataValue(new Variant(NodeIds.RefreshStartEventType));
  private static final DataValue REFRESH_END_TYPE_VALUE =
      new DataValue(new Variant(NodeIds.RefreshEndEventType));
  private static final DataValue REFRESH_START_MESSAGE_VALUE =
      new DataValue(new Variant(REFRESH_START_TEXT));
  private static final DataValue REFRESH_END_MESSAGE_VALUE =
      new DataValue(new Variant(REFRESH_END_TEXT));
  private static final DataValue ZERO_SEVERITY_VALUE = new DataValue(new Variant(USHORT_ZERO));
  private static final DataValue ONE_SEVERITY_VALUE = new DataValue(new Variant(USHORT_ONE));
  private static final DataValue ENABLED_VALUE = new DataValue(new Variant(ENABLED_TEXT));
  private static final DataValue DISABLED_VALUE = new DataValue(new Variant(DISABLED_TEXT));
  private static final DataValue ACTIVE_VALUE = new DataValue(new Variant(ACTIVE_TEXT));
  private static final DataValue INACTIVE_VALUE = new DataValue(new Variant(INACTIVE_TEXT));

  private static final ExpandedNodeId PROPERTY_TYPE_EXPANDED = NodeIds.PropertyType.expanded();
  private static final ExpandedNodeId TWO_STATE_VARIABLE_TYPE_EXPANDED =
      NodeIds.TwoStateVariableType.expanded();
  private static final ExpandedNodeId CONDITION_VARIABLE_TYPE_EXPANDED =
      NodeIds.ConditionVariableType.expanded();
  private static final ExpandedNodeId REFRESH_START_TYPE_EXPANDED =
      NodeIds.RefreshStartEventType.expanded();
  private static final ExpandedNodeId REFRESH_END_TYPE_EXPANDED =
      NodeIds.RefreshEndEventType.expanded();

  private static final QualifiedName QN_EVENT_ID = new QualifiedName(0, "EventId");
  private static final QualifiedName QN_EVENT_TYPE = new QualifiedName(0, "EventType");
  private static final QualifiedName QN_SOURCE_NODE = new QualifiedName(0, "SourceNode");
  private static final QualifiedName QN_SOURCE_NAME = new QualifiedName(0, "SourceName");
  private static final QualifiedName QN_TIME = new QualifiedName(0, "Time");
  private static final QualifiedName QN_RECEIVE_TIME = new QualifiedName(0, "ReceiveTime");
  private static final QualifiedName QN_MESSAGE = new QualifiedName(0, "Message");
  private static final QualifiedName QN_SEVERITY = new QualifiedName(0, "Severity");
  private static final QualifiedName QN_CONDITION_CLASS_ID =
      new QualifiedName(0, "ConditionClassId");
  private static final QualifiedName QN_CONDITION_CLASS_NAME =
      new QualifiedName(0, "ConditionClassName");
  private static final QualifiedName QN_CONDITION_SUB_CLASS_ID =
      new QualifiedName(0, "ConditionSubClassId");
  private static final QualifiedName QN_CONDITION_SUB_CLASS_NAME =
      new QualifiedName(0, "ConditionSubClassName");
  private static final QualifiedName QN_CONDITION_NAME = new QualifiedName(0, "ConditionName");
  private static final QualifiedName QN_BRANCH_ID = new QualifiedName(0, "BranchId");
  private static final QualifiedName QN_RETAIN = new QualifiedName(0, "Retain");
  private static final QualifiedName QN_CLIENT_USER_ID = new QualifiedName(0, "ClientUserId");
  private static final QualifiedName QN_ENABLED_STATE = new QualifiedName(0, "EnabledState");
  private static final QualifiedName QN_ID = new QualifiedName(0, "Id");
  private static final QualifiedName QN_QUALITY = new QualifiedName(0, "Quality");
  private static final QualifiedName QN_LAST_SEVERITY = new QualifiedName(0, "LastSeverity");
  private static final QualifiedName QN_COMMENT = new QualifiedName(0, "Comment");

  private static final LocalizedText DISPLAY_EVENT_ID = LocalizedText.english("EventId");
  private static final LocalizedText DISPLAY_EVENT_TYPE = LocalizedText.english("EventType");
  private static final LocalizedText DISPLAY_SOURCE_NODE = LocalizedText.english("SourceNode");
  private static final LocalizedText DISPLAY_SOURCE_NAME = LocalizedText.english("SourceName");
  private static final LocalizedText DISPLAY_TIME = LocalizedText.english("Time");
  private static final LocalizedText DISPLAY_RECEIVE_TIME = LocalizedText.english("ReceiveTime");
  private static final LocalizedText DISPLAY_MESSAGE = LocalizedText.english("Message");
  private static final LocalizedText DISPLAY_SEVERITY = LocalizedText.english("Severity");
  private static final LocalizedText DISPLAY_CONDITION_CLASS_ID =
      LocalizedText.english("ConditionClassId");
  private static final LocalizedText DISPLAY_CONDITION_CLASS_NAME =
      LocalizedText.english("ConditionClassName");
  private static final LocalizedText DISPLAY_CONDITION_SUB_CLASS_ID =
      LocalizedText.english("ConditionSubClassId");
  private static final LocalizedText DISPLAY_CONDITION_SUB_CLASS_NAME =
      LocalizedText.english("ConditionSubClassName");
  private static final LocalizedText DISPLAY_CONDITION_NAME =
      LocalizedText.english("ConditionName");
  private static final LocalizedText DISPLAY_BRANCH_ID = LocalizedText.english("BranchId");
  private static final LocalizedText DISPLAY_RETAIN = LocalizedText.english("Retain");
  private static final LocalizedText DISPLAY_CLIENT_USER_ID = LocalizedText.english("ClientUserId");
  private static final LocalizedText DISPLAY_ENABLED_STATE = LocalizedText.english("EnabledState");
  private static final LocalizedText DISPLAY_ID = LocalizedText.english("Id");
  private static final LocalizedText DISPLAY_QUALITY = LocalizedText.english("Quality");
  private static final LocalizedText DISPLAY_LAST_SEVERITY = LocalizedText.english("LastSeverity");
  private static final LocalizedText DISPLAY_COMMENT = LocalizedText.english("Comment");
  private static final LocalizedText DISPLAY_ACTIVE_STATE = LocalizedText.english("ActiveState");
  private static final LocalizedText DISPLAY_DATA_ITEM_ID = LocalizedText.english("DataItemId");
  private static final LocalizedText DISPLAY_MT_SEVERITY = LocalizedText.english("MTSeverity");
  private static final LocalizedText DISPLAY_MT_SUB_TYPE_NAME =
      LocalizedText.english("MTSubTypeName");
  private static final LocalizedText DISPLAY_MT_TYPE_NAME = LocalizedText.english("MTTypeName");
  private static final LocalizedText DISPLAY_NATIVE_CODE = LocalizedText.english("NativeCode");
  private static final LocalizedText DISPLAY_NATIVE_SEVERITY =
      LocalizedText.english("NativeSeverity");
  private static final LocalizedText DISPLAY_QUALIFIER = LocalizedText.english("Qualifier");

  private static final long EVENT_ID_SALT;
  private static final long UUID_SALT;
  private static final AtomicLong EVENT_ID_SEQUENCE = new AtomicLong();
  private static final AtomicLong UUID_SEQUENCE = new AtomicLong();

  static {
    var random = new SecureRandom();
    EVENT_ID_SALT = random.nextLong();
    UUID_SALT = random.nextLong();
  }

  private record StandardTypes(
      ObjectTypeNode refreshStartEventType,
      ObjectTypeNode refreshEndEventType,
      VariableTypeNode propertyType,
      VariableTypeNode twoStateVariableType,
      VariableTypeNode conditionVariableType) {}

  private record CompanionTypes(
      UShort namespaceIndex,
      NodeId mtSeverityDataTypeId,
      NodeId qualifierDataTypeId,
      ExpandedNodeId conditionEventTypeExpanded,
      ExpandedNodeId messageEventTypeExpanded,
      DataValue conditionEventTypeValue,
      DataValue messageEventTypeValue,
      ObjectTypeNode conditionEventType,
      ObjectTypeNode messageEventType,
      QualifiedName activeState,
      QualifiedName dataItemId,
      QualifiedName mtSeverity,
      QualifiedName mtSubTypeName,
      QualifiedName mtTypeName,
      QualifiedName nativeCode,
      QualifiedName nativeSeverity,
      QualifiedName qualifier) {}

  private final OpcUaServer server;
  final UaNodeContext context;
  private volatile StandardTypes standard;
  private volatile CompanionTypes companion;

  EventNodes(OpcUaServer server) {
    this.server = server;
    UaNodeManager detached = new UaNodeManager();
    this.context =
        new UaNodeContext() {
          @Override
          public OpcUaServer getServer() {
            return server;
          }

          @Override
          public NodeManager<UaNode> getNodeManager() {
            return detached;
          }
        };
  }

  static ByteString nextEventId() {
    long sequence = EVENT_ID_SEQUENCE.incrementAndGet();
    byte[] bytes = new byte[16];
    putLong(bytes, 0, EVENT_ID_SALT);
    putLong(bytes, 8, sequence);
    return ByteString.of(bytes);
  }

  static UUID nextEphemeralUuid() {
    return new UUID(UUID_SALT, UUID_SEQUENCE.incrementAndGet());
  }

  static UShort severityUShort(int severity) {
    return switch (severity) {
      case 0 -> USHORT_ZERO;
      case 1 -> USHORT_ONE;
      case 500 -> USHORT_WARNING;
      case 1000 -> USHORT_FAULT;
      default -> ushort(severity);
    };
  }

  private static void putLong(byte[] dst, int offset, long value) {
    dst[offset] = (byte) (value >>> 56);
    dst[offset + 1] = (byte) (value >>> 48);
    dst[offset + 2] = (byte) (value >>> 40);
    dst[offset + 3] = (byte) (value >>> 32);
    dst[offset + 4] = (byte) (value >>> 24);
    dst[offset + 5] = (byte) (value >>> 16);
    dst[offset + 6] = (byte) (value >>> 8);
    dst[offset + 7] = (byte) value;
  }

  MTConditionEventTypeNode conditionEvent(ConditionRefresh.Notification notification) {
    return new LightConditionEventNode(this, companionTypes(), notification);
  }

  MTMessageEventTypeNode messageEvent(
      NodeId id,
      NodeId eventTypeId,
      ByteString eventId,
      NodeId sourceNode,
      String sourceName,
      DateTime time,
      DateTime receiveTime,
      LocalizedText message,
      String nativeCode) {
    return new LightMessageEventNode(
        this,
        companionTypes(),
        id,
        eventTypeId,
        eventId,
        sourceNode,
        sourceName,
        time,
        receiveTime,
        message,
        nativeCode);
  }

  RefreshStartEventTypeNode refreshStartEvent() {
    return new LightRefreshStartEventNode(
        this, standardTypes(), new NodeId(1, nextEphemeralUuid()), nextEventId(), DateTime.now());
  }

  RefreshEndEventTypeNode refreshEndEvent() {
    return new LightRefreshEndEventNode(
        this, standardTypes(), new NodeId(1, nextEphemeralUuid()), nextEventId(), DateTime.now());
  }

  private StandardTypes standardTypes() {
    StandardTypes cached = standard;
    if (cached != null) {
      return cached;
    }
    StandardTypes created =
        new StandardTypes(
            resolveObjectType(NodeIds.RefreshStartEventType),
            resolveObjectType(NodeIds.RefreshEndEventType),
            resolveVariableType(NodeIds.PropertyType),
            resolveVariableType(NodeIds.TwoStateVariableType),
            resolveVariableType(NodeIds.ConditionVariableType));
    standard = created;
    return created;
  }

  private CompanionTypes companionTypes() {
    CompanionTypes cached = companion;
    if (cached != null) {
      return cached;
    }
    var table = server.getNamespaceTable();
    UShort ns = table.getIndex(MtConnectNamespace.NAMESPACE_URI);
    if (ns == null) {
      throw new IllegalStateException("MTConnect namespace not registered");
    }
    NodeId conditionEventTypeId =
        MtConnectNodeIds.MTConditionEventType.toNodeId(table).orElseThrow();
    NodeId messageEventTypeId = MtConnectNodeIds.MTMessageEventType.toNodeId(table).orElseThrow();
    NodeId mtSeverityDataTypeId = MtConnectNodeIds.MTSeverityDataType.toNodeId(table).orElseThrow();
    NodeId qualifierDataTypeId = MtConnectNodeIds.QualifierDataType.toNodeId(table).orElseThrow();
    CompanionTypes created =
        new CompanionTypes(
            ns,
            mtSeverityDataTypeId,
            qualifierDataTypeId,
            conditionEventTypeId.expanded(),
            messageEventTypeId.expanded(),
            new DataValue(new Variant(conditionEventTypeId)),
            new DataValue(new Variant(messageEventTypeId)),
            resolveObjectType(conditionEventTypeId),
            resolveObjectType(messageEventTypeId),
            new QualifiedName(ns, "ActiveState"),
            new QualifiedName(ns, "DataItemId"),
            new QualifiedName(ns, "MTSeverity"),
            new QualifiedName(ns, "MTSubTypeName"),
            new QualifiedName(ns, "MTTypeName"),
            new QualifiedName(ns, "NativeCode"),
            new QualifiedName(ns, "NativeSeverity"),
            new QualifiedName(ns, "Qualifier"));
    companion = created;
    return created;
  }

  private ObjectTypeNode resolveObjectType(NodeId typeId) {
    return (ObjectTypeNode)
        server
            .getAddressSpaceManager()
            .getManagedNode(typeId)
            .orElseThrow(() -> new IllegalStateException("Missing ObjectType node: " + typeId));
  }

  private VariableTypeNode resolveVariableType(NodeId typeId) {
    return (VariableTypeNode)
        server
            .getAddressSpaceManager()
            .getManagedNode(typeId)
            .orElseThrow(() -> new IllegalStateException("Missing VariableType node: " + typeId));
  }

  private static NodeId childId(NodeId parentId, String name) {
    return new NodeId(parentId.getNamespaceIndex(), parentId.getIdentifier() + "." + name);
  }

  private static DataValue dataValue(Object value) {
    return value == null ? NULL_VALUE : new DataValue(new Variant(value));
  }

  private static DataValue boolValue(Boolean value) {
    if (value == null) {
      return NULL_VALUE;
    }
    return value ? TRUE_VALUE : FALSE_VALUE;
  }

  private static Optional<UaNode> matchChild(
      NodeId parentId,
      NodeId referenceTypeId,
      UaNode child,
      Predicate<UaNode> nodeFilter,
      Predicate<Reference> refFilter) {
    if (child == null || !nodeFilter.test(child)) {
      return Optional.empty();
    }
    Reference ref = new Reference(parentId, referenceTypeId, child.getNodeId().expanded(), true);
    return refFilter.test(ref) ? Optional.of(child) : Optional.empty();
  }

  private static <T> Optional<T> castProperty(QualifiedProperty<T> property, Object value) {
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(property.getJavaType().cast(value));
    } catch (ClassCastException e) {
      return Optional.empty();
    }
  }

  private static final class LightPropertyNode extends PropertyTypeNode {
    private final EventNodes factory;
    private DataValue dataValue;

    LightPropertyNode(
        EventNodes factory,
        NodeId nodeId,
        QualifiedName browseName,
        LocalizedText displayName,
        DataValue value,
        NodeId dataType,
        Integer valueRank) {
      super(
          factory.context,
          nodeId,
          browseName,
          displayName,
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null,
          value,
          dataType,
          valueRank,
          null);
      this.factory = factory;
      this.dataValue = value;
    }

    @Override
    public VariableTypeNode getTypeDefinitionNode() {
      return factory.standardTypes().propertyType();
    }

    @Override
    public DataValue getValue() {
      return dataValue;
    }

    @Override
    public void setValue(DataValue value) {
      this.dataValue = value;
      super.setValue(value);
    }

    @Override
    public Object getAttribute(AttributeId attributeId) {
      return attributeId == AttributeId.Value ? dataValue : super.getAttribute(attributeId);
    }

    @Override
    public Object getAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.Value
          ? dataValue
          : super.getAttribute(context, attributeId);
    }

    @Override
    public Object readAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.Value ? dataValue : getAttribute(attributeId);
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(getNodeId(), NodeIds.HasTypeDefinition, PROPERTY_TYPE_EXPANDED, true));
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      return Optional.empty();
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      return Optional.empty();
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      return Optional.empty();
    }
  }

  private static final class LightConditionVariableNode extends ConditionVariableTypeNode {
    private final EventNodes factory;
    private DataValue dataValue;

    LightConditionVariableNode(
        EventNodes factory,
        NodeId nodeId,
        QualifiedName browseName,
        LocalizedText displayName,
        DataValue value,
        NodeId dataType) {
      super(
          factory.context,
          nodeId,
          browseName,
          displayName,
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null,
          value,
          dataType,
          SCALAR,
          null);
      this.factory = factory;
      this.dataValue = value;
    }

    @Override
    public VariableTypeNode getTypeDefinitionNode() {
      return factory.standardTypes().conditionVariableType();
    }

    @Override
    public DataValue getValue() {
      return dataValue;
    }

    @Override
    public void setValue(DataValue value) {
      this.dataValue = value;
      super.setValue(value);
    }

    @Override
    public Object getAttribute(AttributeId attributeId) {
      return attributeId == AttributeId.Value ? dataValue : super.getAttribute(attributeId);
    }

    @Override
    public Object getAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.Value
          ? dataValue
          : super.getAttribute(context, attributeId);
    }

    @Override
    public Object readAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.Value ? dataValue : getAttribute(attributeId);
    }

    @Override
    public DateTime getSourceTimestamp() {
      return null;
    }

    @Override
    public PropertyTypeNode getSourceTimestampNode() {
      return null;
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(
              getNodeId(), NodeIds.HasTypeDefinition, CONDITION_VARIABLE_TYPE_EXPANDED, true));
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      return Optional.empty();
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      return Optional.empty();
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      return Optional.empty();
    }
  }

  private static final class LightEnabledStateNode extends TwoStateVariableTypeNode {
    private final EventNodes factory;
    private DataValue dataValue;
    private Boolean id;
    private LightPropertyNode idNode;

    LightEnabledStateNode(EventNodes factory, NodeId nodeId, boolean enabled) {
      super(
          factory.context,
          nodeId,
          QN_ENABLED_STATE,
          DISPLAY_ENABLED_STATE,
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null,
          enabled ? ENABLED_VALUE : DISABLED_VALUE,
          NodeIds.LocalizedText,
          SCALAR,
          null);
      this.factory = factory;
      this.dataValue = enabled ? ENABLED_VALUE : DISABLED_VALUE;
      this.id = enabled;
    }

    @Override
    public VariableTypeNode getTypeDefinitionNode() {
      return factory.standardTypes().twoStateVariableType();
    }

    @Override
    public DataValue getValue() {
      return dataValue;
    }

    @Override
    public void setValue(DataValue value) {
      this.dataValue = value;
      super.setValue(value);
    }

    @Override
    public Object getAttribute(AttributeId attributeId) {
      return attributeId == AttributeId.Value ? dataValue : super.getAttribute(attributeId);
    }

    @Override
    public Object getAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.Value
          ? dataValue
          : super.getAttribute(context, attributeId);
    }

    @Override
    public Object readAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.Value ? dataValue : getAttribute(attributeId);
    }

    @Override
    public Boolean getId() {
      return id;
    }

    @Override
    public synchronized void setId(Boolean value) {
      this.id = value;
      if (idNode != null) {
        idNode.setValue(boolValue(value));
      }
    }

    @Override
    public synchronized PropertyTypeNode getIdNode() {
      if (idNode == null) {
        idNode =
            new LightPropertyNode(
                factory,
                childId(getNodeId(), "Id"),
                QN_ID,
                DISPLAY_ID,
                boolValue(id),
                NodeIds.Boolean,
                SCALAR);
      }
      return idNode;
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      return QN_ID.equals(browseName) ? Optional.ofNullable(id) : Optional.empty();
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      if (Namespaces.OPC_UA.equals(property.getNamespaceUri())
          && "Id".equals(property.getBrowseName())) {
        return castProperty(property, id);
      }
      return Optional.empty();
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      return QN_ID.equals(browseName) ? Optional.of(getIdNode()) : Optional.empty();
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      if (Namespaces.OPC_UA.equals(property.getNamespaceUri())
          && "Id".equals(property.getBrowseName())) {
        return Optional.of(getIdNode());
      }
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      if (QN_ID.equals(browseName)) {
        return matchChild(getNodeId(), NodeIds.HasProperty, getIdNode(), nodeFilter, refFilter);
      }
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      if (Namespaces.OPC_UA.equals(namespaceUri) && "Id".equals(name)) {
        return matchChild(getNodeId(), NodeIds.HasProperty, getIdNode(), nodeFilter, refFilter);
      }
      return Optional.empty();
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(
              getNodeId(), NodeIds.HasTypeDefinition, TWO_STATE_VARIABLE_TYPE_EXPANDED, true),
          new Reference(
              getNodeId(), NodeIds.HasProperty, getIdNode().getNodeId().expanded(), true));
    }
  }

  private static final class LightConditionEventNode extends MTConditionEventTypeNode {
    private static final int SLOT_EVENT_ID = 0;
    private static final int SLOT_EVENT_TYPE = 1;
    private static final int SLOT_SOURCE_NODE = 2;
    private static final int SLOT_SOURCE_NAME = 3;
    private static final int SLOT_TIME = 4;
    private static final int SLOT_RECEIVE_TIME = 5;
    private static final int SLOT_MESSAGE = 6;
    private static final int SLOT_SEVERITY = 7;
    private static final int SLOT_CONDITION_CLASS_ID = 8;
    private static final int SLOT_CONDITION_CLASS_NAME = 9;
    private static final int SLOT_CONDITION_SUB_CLASS_ID = 10;
    private static final int SLOT_CONDITION_SUB_CLASS_NAME = 11;
    private static final int SLOT_CONDITION_NAME = 12;
    private static final int SLOT_BRANCH_ID = 13;
    private static final int SLOT_RETAIN = 14;
    private static final int SLOT_CLIENT_USER_ID = 15;
    private static final int SLOT_ENABLED_STATE = 16;
    private static final int SLOT_QUALITY = 17;
    private static final int SLOT_LAST_SEVERITY = 18;
    private static final int SLOT_COMMENT = 19;
    private static final int SLOT_ACTIVE_STATE = 20;
    private static final int SLOT_DATA_ITEM_ID = 21;
    private static final int SLOT_MT_SEVERITY = 22;
    private static final int SLOT_MT_SUB_TYPE_NAME = 23;
    private static final int SLOT_MT_TYPE_NAME = 24;
    private static final int SLOT_NATIVE_CODE = 25;
    private static final int SLOT_NATIVE_SEVERITY = 26;
    private static final int SLOT_QUALIFIER = 27;
    private static final int SLOT_COUNT = 28;

    private final EventNodes factory;
    private final CompanionTypes companion;
    private final ConditionRefresh.Notification data;
    private UaNode[] children;

    LightConditionEventNode(
        EventNodes factory, CompanionTypes companion, ConditionRefresh.Notification data) {
      super(
          factory.context,
          data.id(),
          companion.conditionEventType().getBrowseName(),
          companion.conditionEventType().getDisplayName(),
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null);
      this.factory = factory;
      this.companion = companion;
      this.data = data;
    }

    @Override
    public ObjectTypeNode getTypeDefinitionNode() {
      return companion.conditionEventType();
    }

    @Override
    public Object readAttribute(AccessContext context, AttributeId attributeId) {
      return attributeId == AttributeId.NodeId ? data.id() : getAttribute(attributeId);
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(
              getNodeId(),
              NodeIds.HasTypeDefinition,
              companion.conditionEventTypeExpanded(),
              true));
    }

    @Override
    public ByteString getEventId() {
      return data.eventId();
    }

    @Override
    public NodeId getEventType() {
      return data.eventTypeId();
    }

    @Override
    public NodeId getSourceNode() {
      return data.sourceNode();
    }

    @Override
    public String getSourceName() {
      return data.sourceName();
    }

    @Override
    public DateTime getTime() {
      return data.time();
    }

    @Override
    public DateTime getReceiveTime() {
      return data.receiveTime();
    }

    @Override
    public TimeZoneDataType getLocalTime() {
      return null;
    }

    @Override
    public LocalizedText getMessage() {
      return data.message();
    }

    @Override
    public UShort getSeverity() {
      return data.severity();
    }

    @Override
    public NodeId getConditionClassId() {
      return data.conditionClassId();
    }

    @Override
    public LocalizedText getConditionClassName() {
      return data.conditionClassName();
    }

    @Override
    public NodeId[] getConditionSubClassId() {
      return data.conditionSubClassId();
    }

    @Override
    public LocalizedText[] getConditionSubClassName() {
      return data.conditionSubClassName();
    }

    @Override
    public String getConditionName() {
      return data.conditionName();
    }

    @Override
    public NodeId getBranchId() {
      return NodeId.NULL_VALUE;
    }

    @Override
    public Boolean getRetain() {
      return data.retain();
    }

    @Override
    public Boolean getSupportsFilteredRetain() {
      return null;
    }

    @Override
    public String getClientUserId() {
      return data.clientUserId();
    }

    @Override
    public LocalizedText getEnabledState() {
      return data.enabled() ? ENABLED_TEXT : DISABLED_TEXT;
    }

    @Override
    public TwoStateVariableTypeNode getEnabledStateNode() {
      return (TwoStateVariableTypeNode) child(SLOT_ENABLED_STATE);
    }

    @Override
    public StatusCode getQuality() {
      return data.quality();
    }

    @Override
    public ConditionVariableTypeNode getQualityNode() {
      return (ConditionVariableTypeNode) child(SLOT_QUALITY);
    }

    @Override
    public UShort getLastSeverity() {
      return data.lastSeverity();
    }

    @Override
    public ConditionVariableTypeNode getLastSeverityNode() {
      return (ConditionVariableTypeNode) child(SLOT_LAST_SEVERITY);
    }

    @Override
    public LocalizedText getComment() {
      return data.message();
    }

    @Override
    public ConditionVariableTypeNode getCommentNode() {
      return (ConditionVariableTypeNode) child(SLOT_COMMENT);
    }

    @Override
    public LocalizedText getActiveState() {
      return data.retain() ? ACTIVE_TEXT : INACTIVE_TEXT;
    }

    @Override
    public String getDataItemId() {
      return data.dataItemId();
    }

    @Override
    public MTSeverityDataType getMtSeverity() {
      return data.mtSeverity();
    }

    @Override
    public String getMtSubTypeName() {
      return data.mtSubTypeName();
    }

    @Override
    public String getMtTypeName() {
      return data.mtTypeName();
    }

    @Override
    public String getNativeCode() {
      return data.nativeCode();
    }

    @Override
    public String getNativeSeverity() {
      return data.nativeSeverity();
    }

    @Override
    public QualifierDataType getQualifier() {
      return data.qualifier();
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      int slot = propertySlot(browseName);
      return slot < 0 ? Optional.empty() : Optional.ofNullable(valueForSlot(slot));
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      int slot = propertySlot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : castProperty(property, valueForSlot(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      int slot = propertySlot(browseName);
      return slot < 0 ? Optional.empty() : Optional.of((VariableNode) child(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      int slot = propertySlot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : Optional.of((VariableNode) child(slot));
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(QualifiedName browseName) {
      int slot = componentSlot(browseName);
      return slot < 0 ? Optional.empty() : Optional.of((VariableNode) child(slot));
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(String namespaceUri, String name) {
      if (!Namespaces.OPC_UA.equals(namespaceUri)) {
        return Optional.empty();
      }
      int slot = uaComponentSlot(name);
      return slot < 0 ? Optional.empty() : Optional.of((VariableNode) child(slot));
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      int slot = anySlot(browseName);
      if (slot < 0) {
        return Optional.empty();
      }
      NodeId refType = isComponentSlot(slot) ? NodeIds.HasComponent : NodeIds.HasProperty;
      return matchChild(getNodeId(), refType, child(slot), nodeFilter, refFilter);
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      int slot = anySlot(namespaceUri, name);
      if (slot < 0) {
        return Optional.empty();
      }
      NodeId refType = isComponentSlot(slot) ? NodeIds.HasComponent : NodeIds.HasProperty;
      return matchChild(getNodeId(), refType, child(slot), nodeFilter, refFilter);
    }

    private static boolean isComponentSlot(int slot) {
      return slot >= SLOT_ENABLED_STATE && slot <= SLOT_COMMENT;
    }

    private int anySlot(QualifiedName browseName) {
      if (browseName == null || browseName.getName() == null) {
        return -1;
      }
      UShort ns = browseName.getNamespaceIndex();
      String name = browseName.getName();
      if (ns.intValue() == 0) {
        int slot = uaPropertySlot(name);
        return slot >= 0 ? slot : uaComponentSlot(name);
      }
      if (ns.equals(companion.namespaceIndex())) {
        return mtPropertySlot(name);
      }
      return -1;
    }

    private int anySlot(String namespaceUri, String name) {
      if (name == null) {
        return -1;
      }
      if (Namespaces.OPC_UA.equals(namespaceUri)) {
        int slot = uaPropertySlot(name);
        return slot >= 0 ? slot : uaComponentSlot(name);
      }
      if (MtConnectNamespace.NAMESPACE_URI.equals(namespaceUri)) {
        return mtPropertySlot(name);
      }
      return -1;
    }

    private int propertySlot(QualifiedName browseName) {
      if (browseName == null || browseName.getName() == null) {
        return -1;
      }
      UShort ns = browseName.getNamespaceIndex();
      if (ns.intValue() == 0) {
        return uaPropertySlot(browseName.getName());
      }
      if (ns.equals(companion.namespaceIndex())) {
        return mtPropertySlot(browseName.getName());
      }
      return -1;
    }

    private int propertySlot(String namespaceUri, String name) {
      if (name == null) {
        return -1;
      }
      if (Namespaces.OPC_UA.equals(namespaceUri)) {
        return uaPropertySlot(name);
      }
      if (MtConnectNamespace.NAMESPACE_URI.equals(namespaceUri)) {
        return mtPropertySlot(name);
      }
      return -1;
    }

    private static int componentSlot(QualifiedName browseName) {
      if (browseName == null || browseName.getNamespaceIndex().intValue() != 0) {
        return -1;
      }
      return uaComponentSlot(browseName.getName());
    }

    private static int uaPropertySlot(String name) {
      return switch (name) {
        case "EventId" -> SLOT_EVENT_ID;
        case "EventType" -> SLOT_EVENT_TYPE;
        case "SourceNode" -> SLOT_SOURCE_NODE;
        case "SourceName" -> SLOT_SOURCE_NAME;
        case "Time" -> SLOT_TIME;
        case "ReceiveTime" -> SLOT_RECEIVE_TIME;
        case "Message" -> SLOT_MESSAGE;
        case "Severity" -> SLOT_SEVERITY;
        case "ConditionClassId" -> SLOT_CONDITION_CLASS_ID;
        case "ConditionClassName" -> SLOT_CONDITION_CLASS_NAME;
        case "ConditionSubClassId" -> SLOT_CONDITION_SUB_CLASS_ID;
        case "ConditionSubClassName" -> SLOT_CONDITION_SUB_CLASS_NAME;
        case "ConditionName" -> SLOT_CONDITION_NAME;
        case "BranchId" -> SLOT_BRANCH_ID;
        case "Retain" -> SLOT_RETAIN;
        case "ClientUserId" -> SLOT_CLIENT_USER_ID;
        default -> -1;
      };
    }

    private static int uaComponentSlot(String name) {
      if (name == null) {
        return -1;
      }
      return switch (name) {
        case "EnabledState" -> SLOT_ENABLED_STATE;
        case "Quality" -> SLOT_QUALITY;
        case "LastSeverity" -> SLOT_LAST_SEVERITY;
        case "Comment" -> SLOT_COMMENT;
        default -> -1;
      };
    }

    private static int mtPropertySlot(String name) {
      return switch (name) {
        case "ActiveState" -> SLOT_ACTIVE_STATE;
        case "DataItemId" -> SLOT_DATA_ITEM_ID;
        case "MTSeverity" -> SLOT_MT_SEVERITY;
        case "MTSubTypeName" -> SLOT_MT_SUB_TYPE_NAME;
        case "MTTypeName" -> SLOT_MT_TYPE_NAME;
        case "NativeCode" -> SLOT_NATIVE_CODE;
        case "NativeSeverity" -> SLOT_NATIVE_SEVERITY;
        case "Qualifier" -> SLOT_QUALIFIER;
        default -> -1;
      };
    }

    private Object valueForSlot(int slot) {
      return switch (slot) {
        case SLOT_EVENT_ID -> data.eventId();
        case SLOT_EVENT_TYPE -> data.eventTypeId();
        case SLOT_SOURCE_NODE -> data.sourceNode();
        case SLOT_SOURCE_NAME -> data.sourceName();
        case SLOT_TIME -> data.time();
        case SLOT_RECEIVE_TIME -> data.receiveTime();
        case SLOT_MESSAGE -> data.message();
        case SLOT_SEVERITY -> data.severity();
        case SLOT_CONDITION_CLASS_ID -> data.conditionClassId();
        case SLOT_CONDITION_CLASS_NAME -> data.conditionClassName();
        case SLOT_CONDITION_SUB_CLASS_ID -> data.conditionSubClassId();
        case SLOT_CONDITION_SUB_CLASS_NAME -> data.conditionSubClassName();
        case SLOT_CONDITION_NAME -> data.conditionName();
        case SLOT_BRANCH_ID -> NodeId.NULL_VALUE;
        case SLOT_RETAIN -> data.retain();
        case SLOT_CLIENT_USER_ID -> data.clientUserId();
        case SLOT_ACTIVE_STATE -> data.retain() ? ACTIVE_TEXT : INACTIVE_TEXT;
        case SLOT_DATA_ITEM_ID -> data.dataItemId();
        case SLOT_MT_SEVERITY -> data.mtSeverity();
        case SLOT_MT_SUB_TYPE_NAME -> data.mtSubTypeName();
        case SLOT_MT_TYPE_NAME -> data.mtTypeName();
        case SLOT_NATIVE_CODE -> data.nativeCode();
        case SLOT_NATIVE_SEVERITY -> data.nativeSeverity();
        case SLOT_QUALIFIER -> data.qualifier();
        default -> null;
      };
    }

    private synchronized UaNode child(int slot) {
      if (children == null) {
        children = new UaNode[SLOT_COUNT];
      }
      UaNode node = children[slot];
      if (node == null) {
        node = createChild(slot);
        children[slot] = node;
      }
      return node;
    }

    private UaNode createChild(int slot) {
      NodeId parentId = getNodeId();
      return switch (slot) {
        case SLOT_EVENT_ID ->
            property(
                parentId,
                QN_EVENT_ID,
                DISPLAY_EVENT_ID,
                dataValue(data.eventId()),
                NodeIds.ByteString,
                SCALAR);
        case SLOT_EVENT_TYPE ->
            property(
                parentId,
                QN_EVENT_TYPE,
                DISPLAY_EVENT_TYPE,
                companion.conditionEventTypeValue(),
                NodeIds.NodeId,
                SCALAR);
        case SLOT_SOURCE_NODE ->
            property(
                parentId,
                QN_SOURCE_NODE,
                DISPLAY_SOURCE_NODE,
                dataValue(data.sourceNode()),
                NodeIds.NodeId,
                SCALAR);
        case SLOT_SOURCE_NAME ->
            property(
                parentId,
                QN_SOURCE_NAME,
                DISPLAY_SOURCE_NAME,
                dataValue(data.sourceName()),
                NodeIds.String,
                SCALAR);
        case SLOT_TIME ->
            property(
                parentId, QN_TIME, DISPLAY_TIME, dataValue(data.time()), NodeIds.UtcTime, SCALAR);
        case SLOT_RECEIVE_TIME ->
            property(
                parentId,
                QN_RECEIVE_TIME,
                DISPLAY_RECEIVE_TIME,
                dataValue(data.receiveTime()),
                NodeIds.UtcTime,
                SCALAR);
        case SLOT_MESSAGE ->
            property(
                parentId,
                QN_MESSAGE,
                DISPLAY_MESSAGE,
                dataValue(data.message()),
                NodeIds.LocalizedText,
                SCALAR);
        case SLOT_SEVERITY ->
            property(
                parentId,
                QN_SEVERITY,
                DISPLAY_SEVERITY,
                dataValue(data.severity()),
                NodeIds.UInt16,
                SCALAR);
        case SLOT_CONDITION_CLASS_ID ->
            property(
                parentId,
                QN_CONDITION_CLASS_ID,
                DISPLAY_CONDITION_CLASS_ID,
                dataValue(data.conditionClassId()),
                NodeIds.NodeId,
                SCALAR);
        case SLOT_CONDITION_CLASS_NAME ->
            property(
                parentId,
                QN_CONDITION_CLASS_NAME,
                DISPLAY_CONDITION_CLASS_NAME,
                dataValue(data.conditionClassName()),
                NodeIds.LocalizedText,
                SCALAR);
        case SLOT_CONDITION_SUB_CLASS_ID ->
            property(
                parentId,
                QN_CONDITION_SUB_CLASS_ID,
                DISPLAY_CONDITION_SUB_CLASS_ID,
                dataValue(data.conditionSubClassId()),
                NodeIds.NodeId,
                ONE_DIM);
        case SLOT_CONDITION_SUB_CLASS_NAME ->
            property(
                parentId,
                QN_CONDITION_SUB_CLASS_NAME,
                DISPLAY_CONDITION_SUB_CLASS_NAME,
                dataValue(data.conditionSubClassName()),
                NodeIds.LocalizedText,
                ONE_DIM);
        case SLOT_CONDITION_NAME ->
            property(
                parentId,
                QN_CONDITION_NAME,
                DISPLAY_CONDITION_NAME,
                dataValue(data.conditionName()),
                NodeIds.String,
                SCALAR);
        case SLOT_BRANCH_ID ->
            property(
                parentId, QN_BRANCH_ID, DISPLAY_BRANCH_ID, BRANCH_ID_VALUE, NodeIds.NodeId, SCALAR);
        case SLOT_RETAIN ->
            property(
                parentId,
                QN_RETAIN,
                DISPLAY_RETAIN,
                data.retain() ? TRUE_VALUE : FALSE_VALUE,
                NodeIds.Boolean,
                SCALAR);
        case SLOT_CLIENT_USER_ID ->
            property(
                parentId,
                QN_CLIENT_USER_ID,
                DISPLAY_CLIENT_USER_ID,
                dataValue(data.clientUserId()),
                NodeIds.String,
                SCALAR);
        case SLOT_ENABLED_STATE ->
            new LightEnabledStateNode(factory, childId(parentId, "EnabledState"), data.enabled());
        case SLOT_QUALITY ->
            new LightConditionVariableNode(
                factory,
                childId(parentId, "Quality"),
                QN_QUALITY,
                DISPLAY_QUALITY,
                dataValue(data.quality()),
                NodeIds.StatusCode);
        case SLOT_LAST_SEVERITY ->
            new LightConditionVariableNode(
                factory,
                childId(parentId, "LastSeverity"),
                QN_LAST_SEVERITY,
                DISPLAY_LAST_SEVERITY,
                dataValue(data.lastSeverity()),
                NodeIds.UInt16);
        case SLOT_COMMENT ->
            new LightConditionVariableNode(
                factory,
                childId(parentId, "Comment"),
                QN_COMMENT,
                DISPLAY_COMMENT,
                dataValue(data.message()),
                NodeIds.LocalizedText);
        case SLOT_ACTIVE_STATE ->
            property(
                parentId,
                companion.activeState(),
                DISPLAY_ACTIVE_STATE,
                data.retain() ? ACTIVE_VALUE : INACTIVE_VALUE,
                NodeIds.LocalizedText,
                SCALAR);
        case SLOT_DATA_ITEM_ID ->
            property(
                parentId,
                companion.dataItemId(),
                DISPLAY_DATA_ITEM_ID,
                dataValue(data.dataItemId()),
                NodeIds.String,
                SCALAR);
        case SLOT_MT_SEVERITY ->
            property(
                parentId,
                companion.mtSeverity(),
                DISPLAY_MT_SEVERITY,
                dataValue(data.mtSeverity()),
                companion.mtSeverityDataTypeId(),
                SCALAR);
        case SLOT_MT_SUB_TYPE_NAME ->
            property(
                parentId,
                companion.mtSubTypeName(),
                DISPLAY_MT_SUB_TYPE_NAME,
                dataValue(data.mtSubTypeName()),
                NodeIds.String,
                SCALAR);
        case SLOT_MT_TYPE_NAME ->
            property(
                parentId,
                companion.mtTypeName(),
                DISPLAY_MT_TYPE_NAME,
                dataValue(data.mtTypeName()),
                NodeIds.String,
                SCALAR);
        case SLOT_NATIVE_CODE ->
            property(
                parentId,
                companion.nativeCode(),
                DISPLAY_NATIVE_CODE,
                dataValue(data.nativeCode()),
                NodeIds.String,
                SCALAR);
        case SLOT_NATIVE_SEVERITY ->
            property(
                parentId,
                companion.nativeSeverity(),
                DISPLAY_NATIVE_SEVERITY,
                dataValue(data.nativeSeverity()),
                NodeIds.String,
                SCALAR);
        case SLOT_QUALIFIER ->
            property(
                parentId,
                companion.qualifier(),
                DISPLAY_QUALIFIER,
                dataValue(data.qualifier()),
                companion.qualifierDataTypeId(),
                SCALAR);
        default -> throw new IllegalArgumentException("Unknown slot: " + slot);
      };
    }

    private LightPropertyNode property(
        NodeId parentId,
        QualifiedName browseName,
        LocalizedText displayName,
        DataValue value,
        NodeId dataType,
        Integer valueRank) {
      return new LightPropertyNode(
          factory,
          childId(parentId, browseName.getName()),
          browseName,
          displayName,
          value,
          dataType,
          valueRank);
    }
  }

  private static final class LightMessageEventNode extends MTMessageEventTypeNode {
    private static final int SLOT_EVENT_ID = 0;
    private static final int SLOT_EVENT_TYPE = 1;
    private static final int SLOT_SOURCE_NODE = 2;
    private static final int SLOT_SOURCE_NAME = 3;
    private static final int SLOT_TIME = 4;
    private static final int SLOT_RECEIVE_TIME = 5;
    private static final int SLOT_MESSAGE = 6;
    private static final int SLOT_SEVERITY = 7;
    private static final int SLOT_NATIVE_CODE = 8;
    private static final int SLOT_COUNT = 9;

    private final EventNodes factory;
    private final CompanionTypes companion;
    private final NodeId eventTypeId;
    private final ByteString eventId;
    private final NodeId sourceNode;
    private final String sourceName;
    private final DateTime time;
    private final DateTime receiveTime;
    private final LocalizedText message;
    private final String nativeCode;
    private LightPropertyNode[] children;

    LightMessageEventNode(
        EventNodes factory,
        CompanionTypes companion,
        NodeId id,
        NodeId eventTypeId,
        ByteString eventId,
        NodeId sourceNode,
        String sourceName,
        DateTime time,
        DateTime receiveTime,
        LocalizedText message,
        String nativeCode) {
      super(
          factory.context,
          id,
          companion.messageEventType().getBrowseName(),
          companion.messageEventType().getDisplayName(),
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null);
      this.factory = factory;
      this.companion = companion;
      this.eventTypeId = eventTypeId;
      this.eventId = eventId;
      this.sourceNode = sourceNode;
      this.sourceName = sourceName;
      this.time = time;
      this.receiveTime = receiveTime;
      this.message = message;
      this.nativeCode = nativeCode;
    }

    @Override
    public ObjectTypeNode getTypeDefinitionNode() {
      return companion.messageEventType();
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(
              getNodeId(), NodeIds.HasTypeDefinition, companion.messageEventTypeExpanded(), true));
    }

    @Override
    public ByteString getEventId() {
      return eventId;
    }

    @Override
    public NodeId getEventType() {
      return eventTypeId;
    }

    @Override
    public NodeId getSourceNode() {
      return sourceNode;
    }

    @Override
    public String getSourceName() {
      return sourceName;
    }

    @Override
    public DateTime getTime() {
      return time;
    }

    @Override
    public DateTime getReceiveTime() {
      return receiveTime;
    }

    @Override
    public TimeZoneDataType getLocalTime() {
      return null;
    }

    @Override
    public LocalizedText getMessage() {
      return message;
    }

    @Override
    public UShort getSeverity() {
      return USHORT_ONE;
    }

    @Override
    public String getNativeCode() {
      return nativeCode;
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      int slot = slot(browseName);
      return slot < 0 ? Optional.empty() : Optional.ofNullable(valueForSlot(slot));
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      int slot = slot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : castProperty(property, valueForSlot(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      int slot = slot(browseName);
      return slot < 0 ? Optional.empty() : Optional.of(child(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      int slot = slot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : Optional.of(child(slot));
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      int slot = slot(browseName);
      return slot < 0
          ? Optional.empty()
          : matchChild(getNodeId(), NodeIds.HasProperty, child(slot), nodeFilter, refFilter);
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      int slot = slot(namespaceUri, name);
      return slot < 0
          ? Optional.empty()
          : matchChild(getNodeId(), NodeIds.HasProperty, child(slot), nodeFilter, refFilter);
    }

    private int slot(QualifiedName browseName) {
      if (browseName == null || browseName.getName() == null) {
        return -1;
      }
      UShort ns = browseName.getNamespaceIndex();
      if (ns.intValue() == 0) {
        return baseEventSlot(browseName.getName());
      }
      if (ns.equals(companion.namespaceIndex()) && "NativeCode".equals(browseName.getName())) {
        return SLOT_NATIVE_CODE;
      }
      return -1;
    }

    private int slot(String namespaceUri, String name) {
      if (name == null) {
        return -1;
      }
      if (Namespaces.OPC_UA.equals(namespaceUri)) {
        return baseEventSlot(name);
      }
      if (MtConnectNamespace.NAMESPACE_URI.equals(namespaceUri) && "NativeCode".equals(name)) {
        return SLOT_NATIVE_CODE;
      }
      return -1;
    }

    private Object valueForSlot(int slot) {
      return switch (slot) {
        case SLOT_EVENT_ID -> eventId;
        case SLOT_EVENT_TYPE -> eventTypeId;
        case SLOT_SOURCE_NODE -> sourceNode;
        case SLOT_SOURCE_NAME -> sourceName;
        case SLOT_TIME -> time;
        case SLOT_RECEIVE_TIME -> receiveTime;
        case SLOT_MESSAGE -> message;
        case SLOT_SEVERITY -> USHORT_ONE;
        case SLOT_NATIVE_CODE -> nativeCode;
        default -> null;
      };
    }

    private synchronized LightPropertyNode child(int slot) {
      if (children == null) {
        children = new LightPropertyNode[SLOT_COUNT];
      }
      LightPropertyNode node = children[slot];
      if (node == null) {
        NodeId parentId = getNodeId();
        node =
            switch (slot) {
              case SLOT_EVENT_ID ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "EventId"),
                      QN_EVENT_ID,
                      DISPLAY_EVENT_ID,
                      dataValue(eventId),
                      NodeIds.ByteString,
                      SCALAR);
              case SLOT_EVENT_TYPE ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "EventType"),
                      QN_EVENT_TYPE,
                      DISPLAY_EVENT_TYPE,
                      companion.messageEventTypeValue(),
                      NodeIds.NodeId,
                      SCALAR);
              case SLOT_SOURCE_NODE ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "SourceNode"),
                      QN_SOURCE_NODE,
                      DISPLAY_SOURCE_NODE,
                      dataValue(sourceNode),
                      NodeIds.NodeId,
                      SCALAR);
              case SLOT_SOURCE_NAME ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "SourceName"),
                      QN_SOURCE_NAME,
                      DISPLAY_SOURCE_NAME,
                      dataValue(sourceName),
                      NodeIds.String,
                      SCALAR);
              case SLOT_TIME ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "Time"),
                      QN_TIME,
                      DISPLAY_TIME,
                      dataValue(time),
                      NodeIds.UtcTime,
                      SCALAR);
              case SLOT_RECEIVE_TIME ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "ReceiveTime"),
                      QN_RECEIVE_TIME,
                      DISPLAY_RECEIVE_TIME,
                      dataValue(receiveTime),
                      NodeIds.UtcTime,
                      SCALAR);
              case SLOT_MESSAGE ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "Message"),
                      QN_MESSAGE,
                      DISPLAY_MESSAGE,
                      dataValue(message),
                      NodeIds.LocalizedText,
                      SCALAR);
              case SLOT_SEVERITY ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "Severity"),
                      QN_SEVERITY,
                      DISPLAY_SEVERITY,
                      ONE_SEVERITY_VALUE,
                      NodeIds.UInt16,
                      SCALAR);
              case SLOT_NATIVE_CODE ->
                  new LightPropertyNode(
                      factory,
                      childId(parentId, "NativeCode"),
                      companion.nativeCode(),
                      DISPLAY_NATIVE_CODE,
                      dataValue(nativeCode),
                      NodeIds.String,
                      SCALAR);
              default -> throw new IllegalArgumentException("Unknown slot: " + slot);
            };
        children[slot] = node;
      }
      return node;
    }
  }

  private static int baseEventSlot(String name) {
    return switch (name) {
      case "EventId" -> 0;
      case "EventType" -> 1;
      case "SourceNode" -> 2;
      case "SourceName" -> 3;
      case "Time" -> 4;
      case "ReceiveTime" -> 5;
      case "Message" -> 6;
      case "Severity" -> 7;
      default -> -1;
    };
  }

  private static final class RefreshMarkerSupport {
    private final EventNodes factory;
    private final NodeId nodeId;
    private final NodeId eventType;
    private final DataValue eventTypeValue;
    private final LocalizedText message;
    private final DataValue messageValue;
    private final ByteString eventId;
    private final DateTime now;
    private LightPropertyNode[] children;

    RefreshMarkerSupport(
        EventNodes factory,
        NodeId nodeId,
        NodeId eventType,
        DataValue eventTypeValue,
        LocalizedText message,
        DataValue messageValue,
        ByteString eventId,
        DateTime now) {
      this.factory = factory;
      this.nodeId = nodeId;
      this.eventType = eventType;
      this.eventTypeValue = eventTypeValue;
      this.message = message;
      this.messageValue = messageValue;
      this.eventId = eventId;
      this.now = now;
    }

    int slot(QualifiedName browseName) {
      if (browseName == null
          || browseName.getNamespaceIndex().intValue() != 0
          || browseName.getName() == null) {
        return -1;
      }
      return baseEventSlot(browseName.getName());
    }

    int slot(String namespaceUri, String name) {
      if (name == null || !Namespaces.OPC_UA.equals(namespaceUri)) {
        return -1;
      }
      return baseEventSlot(name);
    }

    Object valueForSlot(int slot) {
      return switch (slot) {
        case 0 -> eventId;
        case 1 -> eventType;
        case 2 -> NodeIds.Server;
        case 3 -> "Server";
        case 4, 5 -> now;
        case 6 -> message;
        case 7 -> USHORT_ZERO;
        default -> null;
      };
    }

    synchronized LightPropertyNode child(int slot) {
      if (children == null) {
        children = new LightPropertyNode[8];
      }
      LightPropertyNode node = children[slot];
      if (node == null) {
        node =
            switch (slot) {
              case 0 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "EventId"),
                      QN_EVENT_ID,
                      DISPLAY_EVENT_ID,
                      dataValue(eventId),
                      NodeIds.ByteString,
                      SCALAR);
              case 1 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "EventType"),
                      QN_EVENT_TYPE,
                      DISPLAY_EVENT_TYPE,
                      eventTypeValue,
                      NodeIds.NodeId,
                      SCALAR);
              case 2 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "SourceNode"),
                      QN_SOURCE_NODE,
                      DISPLAY_SOURCE_NODE,
                      SERVER_NODE_VALUE,
                      NodeIds.NodeId,
                      SCALAR);
              case 3 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "SourceName"),
                      QN_SOURCE_NAME,
                      DISPLAY_SOURCE_NAME,
                      SERVER_NAME_VALUE,
                      NodeIds.String,
                      SCALAR);
              case 4 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "Time"),
                      QN_TIME,
                      DISPLAY_TIME,
                      dataValue(now),
                      NodeIds.UtcTime,
                      SCALAR);
              case 5 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "ReceiveTime"),
                      QN_RECEIVE_TIME,
                      DISPLAY_RECEIVE_TIME,
                      dataValue(now),
                      NodeIds.UtcTime,
                      SCALAR);
              case 6 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "Message"),
                      QN_MESSAGE,
                      DISPLAY_MESSAGE,
                      messageValue,
                      NodeIds.LocalizedText,
                      SCALAR);
              case 7 ->
                  new LightPropertyNode(
                      factory,
                      childId(nodeId, "Severity"),
                      QN_SEVERITY,
                      DISPLAY_SEVERITY,
                      ZERO_SEVERITY_VALUE,
                      NodeIds.UInt16,
                      SCALAR);
              default -> throw new IllegalArgumentException("Unknown slot: " + slot);
            };
        children[slot] = node;
      }
      return node;
    }
  }

  private static final class LightRefreshStartEventNode extends RefreshStartEventTypeNode {
    private final ObjectTypeNode typeNode;
    private final RefreshMarkerSupport support;

    LightRefreshStartEventNode(
        EventNodes factory, StandardTypes standard, NodeId id, ByteString eventId, DateTime now) {
      super(
          factory.context,
          id,
          standard.refreshStartEventType().getBrowseName(),
          standard.refreshStartEventType().getDisplayName(),
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null);
      this.typeNode = standard.refreshStartEventType();
      this.support =
          new RefreshMarkerSupport(
              factory,
              id,
              NodeIds.RefreshStartEventType,
              REFRESH_START_TYPE_VALUE,
              REFRESH_START_TEXT,
              REFRESH_START_MESSAGE_VALUE,
              eventId,
              now);
    }

    @Override
    public ObjectTypeNode getTypeDefinitionNode() {
      return typeNode;
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(getNodeId(), NodeIds.HasTypeDefinition, REFRESH_START_TYPE_EXPANDED, true));
    }

    @Override
    public ByteString getEventId() {
      return support.eventId;
    }

    @Override
    public NodeId getEventType() {
      return NodeIds.RefreshStartEventType;
    }

    @Override
    public NodeId getSourceNode() {
      return NodeIds.Server;
    }

    @Override
    public String getSourceName() {
      return "Server";
    }

    @Override
    public DateTime getTime() {
      return support.now;
    }

    @Override
    public DateTime getReceiveTime() {
      return support.now;
    }

    @Override
    public TimeZoneDataType getLocalTime() {
      return null;
    }

    @Override
    public LocalizedText getMessage() {
      return REFRESH_START_TEXT;
    }

    @Override
    public UShort getSeverity() {
      return USHORT_ZERO;
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      int slot = support.slot(browseName);
      return slot < 0 ? Optional.empty() : Optional.ofNullable(support.valueForSlot(slot));
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      int slot = support.slot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : castProperty(property, support.valueForSlot(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      int slot = support.slot(browseName);
      return slot < 0 ? Optional.empty() : Optional.of(support.child(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      int slot = support.slot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : Optional.of(support.child(slot));
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      int slot = support.slot(browseName);
      return slot < 0
          ? Optional.empty()
          : matchChild(
              getNodeId(), NodeIds.HasProperty, support.child(slot), nodeFilter, refFilter);
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      int slot = support.slot(namespaceUri, name);
      return slot < 0
          ? Optional.empty()
          : matchChild(
              getNodeId(), NodeIds.HasProperty, support.child(slot), nodeFilter, refFilter);
    }
  }

  private static final class LightRefreshEndEventNode extends RefreshEndEventTypeNode {
    private final ObjectTypeNode typeNode;
    private final RefreshMarkerSupport support;

    LightRefreshEndEventNode(
        EventNodes factory, StandardTypes standard, NodeId id, ByteString eventId, DateTime now) {
      super(
          factory.context,
          id,
          standard.refreshEndEventType().getBrowseName(),
          standard.refreshEndEventType().getDisplayName(),
          LocalizedText.NULL_VALUE,
          UInteger.MIN,
          UInteger.MIN,
          null,
          null,
          null);
      this.typeNode = standard.refreshEndEventType();
      this.support =
          new RefreshMarkerSupport(
              factory,
              id,
              NodeIds.RefreshEndEventType,
              REFRESH_END_TYPE_VALUE,
              REFRESH_END_TEXT,
              REFRESH_END_MESSAGE_VALUE,
              eventId,
              now);
    }

    @Override
    public ObjectTypeNode getTypeDefinitionNode() {
      return typeNode;
    }

    @Override
    public List<Reference> getReferences() {
      return List.of(
          new Reference(getNodeId(), NodeIds.HasTypeDefinition, REFRESH_END_TYPE_EXPANDED, true));
    }

    @Override
    public ByteString getEventId() {
      return support.eventId;
    }

    @Override
    public NodeId getEventType() {
      return NodeIds.RefreshEndEventType;
    }

    @Override
    public NodeId getSourceNode() {
      return NodeIds.Server;
    }

    @Override
    public String getSourceName() {
      return "Server";
    }

    @Override
    public DateTime getTime() {
      return support.now;
    }

    @Override
    public DateTime getReceiveTime() {
      return support.now;
    }

    @Override
    public TimeZoneDataType getLocalTime() {
      return null;
    }

    @Override
    public LocalizedText getMessage() {
      return REFRESH_END_TEXT;
    }

    @Override
    public UShort getSeverity() {
      return USHORT_ZERO;
    }

    @Override
    public Optional<Object> getProperty(QualifiedName browseName) {
      int slot = support.slot(browseName);
      return slot < 0 ? Optional.empty() : Optional.ofNullable(support.valueForSlot(slot));
    }

    @Override
    public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
      int slot = support.slot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : castProperty(property, support.valueForSlot(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
      int slot = support.slot(browseName);
      return slot < 0 ? Optional.empty() : Optional.of(support.child(slot));
    }

    @Override
    public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
      int slot = support.slot(property.getNamespaceUri(), property.getBrowseName());
      return slot < 0 ? Optional.empty() : Optional.of(support.child(slot));
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<VariableNode> getVariableComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(QualifiedName browseName) {
      return Optional.empty();
    }

    @Override
    protected Optional<ObjectNode> getObjectComponent(String namespaceUri, String name) {
      return Optional.empty();
    }

    @Override
    public Optional<UaNode> findNode(
        QualifiedName browseName, Predicate<UaNode> nodeFilter, Predicate<Reference> refFilter) {
      int slot = support.slot(browseName);
      return slot < 0
          ? Optional.empty()
          : matchChild(
              getNodeId(), NodeIds.HasProperty, support.child(slot), nodeFilter, refFilter);
    }

    @Override
    public Optional<UaNode> findNode(
        String namespaceUri,
        String name,
        Predicate<UaNode> nodeFilter,
        Predicate<Reference> refFilter) {
      int slot = support.slot(namespaceUri, name);
      return slot < 0
          ? Optional.empty()
          : matchChild(
              getNodeId(), NodeIds.HasProperty, support.child(slot), nodeFilter, refFilter);
    }
  }
}
