package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.AssetValue.*;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/**
 * Project declarations in the instance namespace. The same definitions drive projection and type
 * browsing. A local XML name only has meaning within its declaring type.
 */
final class AssetModel {
  private static final Set<String> REQUIRED = Set.of("assetId", "assetType", "timestamp", "xml");

  record Field(String name, Type type, AssetValue value, String key, String unit) {
    NodeId definition() {
      return type == null ? NodeIds.BaseDataVariableType : type.id;
    }
  }

  static final class Type {
    final NodeId id;
    final Map<String, AssetValue> attributes = new LinkedHashMap<>();
    final Map<String, Field> children = new LinkedHashMap<>();
    final AssetValue scalar;
    String textField;

    Type(NodeId id, AssetValue scalar) {
      this.id = id;
      this.scalar = scalar;
    }

    String propertyName(String name) {
      String label = Character.toUpperCase(name.charAt(0)) + name.substring(1);
      // Some Parameter encodings use attributes and others use child elements for bounds.
      return children.containsKey(label) ? label + "Attribute" : label;
    }

    Type attributes(AssetValue value, String... names) {
      for (String name : names) {
        attributes.put(name, value);
      }
      return this;
    }

    Type values(AssetValue value, String... names) {
      for (String name : names) {
        children.put(name, new Field(name, null, value, null, null));
      }
      return this;
    }

    Type component(String name, Type type) {
      return component(name, type, null);
    }

    Type component(String name, Type type, String key) {
      children.put(name, new Field(name, type, type.scalar, key, null));
      return this;
    }

    Type measurements(Type measurement, String unit, String... names) {
      for (String name : names) {
        children.put(name, new Field(name, measurement, NUMBER, null, unit));
      }
      return this;
    }
  }

  private final Nodes nodes;
  private final Map<String, Type> types = new LinkedHashMap<>();
  private final Map<String, Type> assets = new LinkedHashMap<>();
  final Type base;
  final Type life;
  final Type measurement;

  AssetModel(Nodes nodes) {
    this.nodes = nodes;
    base =
        object("Asset")
            .attributes(
                TEXT,
                "assetId",
                "assetType",
                "deviceUuid",
                "hash",
                "xml",
                "model",
                "serialNumber",
                "station")
            .attributes(STRINGS, "manufacturers")
            .attributes(TIME, "timestamp")
            .attributes(FLAG, "removed", "structureTruncated")
            .values(TEXT, "Description");
    // AnalogItemType requires EURange. Most agents report no bounds at all.
    life =
        define("ToolLife", NUMBER, NodeIds.BaseAnalogType)
            .attributes(TEXT, "type", "countDirection", "units")
            .attributes(NUMBER, "initial", "limit", "warning");
    measurement =
        define("Measurement", NUMBER, NodeIds.BaseAnalogType)
            .attributes(TEXT, "code", "units", "nativeUnits")
            .attributes(INTEGER, "significantDigits")
            .attributes(NUMBER, "nominal", "minimum", "maximum");
    tools();
    materials();
    documents();
    production();
    types.forEach(this::declare);
    nodes.install(null);
    nodes.getServer().updateObjectTypeTree();
    nodes.getServer().updateVariableTypeTree();
  }

  Type asset(String name) {
    return assets.getOrDefault(name, base);
  }

  private void tools() {
    var measurements =
        object("Measurements")
            .measurements(measurement, "GRAM", "Weight")
            .measurements(
                measurement,
                "DEGREE",
                "DriveAngle",
                "InclinationAngle",
                "PointAngle",
                "StepIncludedAngle",
                "ToolCuttingEdgeAngle",
                "ToolLeadAngle",
                "ToolOrientation")
            .measurements(
                measurement,
                "MILLIMETER",
                "BodyDiameterMax",
                "BodyLengthMax",
                "ChamferFlatLength",
                "ChamferWidth",
                "CornerRadius",
                "CuttingDiameter",
                "CuttingDiameterMax",
                "CuttingEdgeLength",
                "CuttingHeight",
                "CuttingReferencePoint",
                "CuttingReferencePoiint",
                "DepthOfCutMax",
                "FlangeDiameter",
                "FlangeDiameterMax",
                "FunctionalLength",
                "FunctionalWidth",
                "IncribedCircleDiameter",
                "InscribedCircleDiameter",
                "InsertWidth",
                "OverallToolLength",
                "ProtrudingLength",
                "ShankDiameter",
                "ShankHeight",
                "ShankLength",
                "StepDiameterLength",
                "UsableLengthMax",
                "WiperEdgeLength");
    var item =
        object("CuttingItem")
            .attributes(TEXT, "indices", "itemId", "grade")
            .attributes(STRINGS, "manufacturers")
            .values(TEXT, "Description", "Locus", "ProgramToolGroup", "ProgramToolNumber")
            .values(STRINGS, "CutterStatus")
            .component("Measurements", measurements)
            .component("ItemLife", life, "type");
    var items =
        object("CuttingItems").attributes(COUNT, "count").component("CuttingItem", item, "indices");
    var location =
        define("ToolLocation", TEXT, NodeIds.BaseDataVariableType)
            .attributes(
                TEXT,
                "type",
                "turret",
                "toolMagazine",
                "toolRack",
                "toolBar",
                "automaticToolChanger")
            .attributes(INTEGER, "negativeOverlap", "positiveOverlap");
    var recondition =
        define("ReconditionCount", COUNT, NodeIds.BaseDataVariableType)
            .attributes(COUNT, "maximumCount");
    var cycle =
        object("CuttingToolLifeCycle")
            .values(STRINGS, "CutterStatus")
            .values(TEXT, "ProgramToolGroup", "ProgramToolNumber", "ConnectionCodeMachineSide")
            .component("ReconditionCount", recondition)
            .component("Location", location)
            .component("ToolLife", life, "type")
            .component("CuttingToolLife", life, "type")
            .component("CuttingItems", items)
            .component("Measurements", measurements)
            .measurements(measurement, "REVOLUTION/MINUTE", "ProcessSpindleSpeed")
            .measurements(measurement, "MILLIMETER/SECOND", "ProcessFeedRate");
    var definition = object("CuttingToolDefinition").attributes(TEXT, "format");
    var reference =
        define("CuttingToolArchetypeReference", TEXT, NodeIds.BaseDataVariableType)
            .attributes(TEXT, "source");
    var tool = root("CuttingTool").component("CuttingToolArchetypeReference", reference);
    for (Type type : List.of(tool, root("CuttingToolArchetype"))) {
      type.attributes(TEXT, "toolId").component("CuttingToolDefinition", definition);
      type.children.put("CuttingToolLifeCycle", new Field("LifeCycle", cycle, null, null, null));
    }
  }

  private void materials() {
    var material =
        object("Material")
            .attributes(TEXT, "id", "name", "type")
            .values(TEXT, "Lot", "Manufacturer", "ManufacturingCode", "MaterialCode")
            .values(TIME, "ManufacturingDate");
    root("RawMaterial")
        .attributes(TEXT, "name", "containerType", "processKind")
        .values(TEXT, "Form")
        .values(FLAG, "HasMaterial")
        .values(TIME, "ManufacturingDate", "FirstUseDate", "LastUseDate")
        .values(COUNT, "InitialQuantity", "CurrentQuantity")
        .values(DIMENSION, "InitialDimension", "CurrentDimension")
        .measurements(measurement, "CUBIC_MILLIMETER", "InitialVolume", "CurrentVolume")
        .component("Material", material);

    var physical =
        object("PhysicalMeasurements")
            .measurements(
                measurement,
                null,
                "Height",
                "Width",
                "Length",
                "Swing",
                "Weight",
                "LoadedHeight",
                "LoadedWidth",
                "LoadedLength",
                "LoadedSwing",
                "LoadedWeight");
    for (String name : List.of("Pallet", "Fixture")) {
      root(name)
          .values(TEXT, name + "Id", "ClampingMethod", "MountingMethod")
          .values(INTEGER, name + "Number")
          .values(
              TIME, "ManufactureDate", "CalibrationDate", "InspectionDate", "NextInspectionDate")
          .component("Measurements", physical);
    }
    assets.get("Pallet").values(TEXT, "Type");
  }

  private void documents() {
    var property =
        define("FileProperty", TEXT, NodeIds.BaseDataVariableType).attributes(TEXT, "name");
    var comment =
        define("FileComment", TEXT, NodeIds.BaseDataVariableType).attributes(TIME, "timestamp");
    var properties = object("FileProperties").component("FileProperty", property, "name");
    var comments = object("FileComments").component("FileComment", comment, "timestamp");
    var file = root("File");
    for (Type type : List.of(file, root("FileArchetype"))) {
      type.attributes(TEXT, "name", "mediaType", "applicationCategory", "applicationType")
          .component("FileProperties", properties)
          .component("FileComments", comments);
    }
    file.attributes(TEXT, "versionId", "state")
        .attributes(SIZE, "size")
        .values(TEXT, "Signature", "PublicKey")
        .values(TIME, "CreationTime", "ModificationTime")
        .component("FileLocation", object("FileLocation").attributes(TEXT, "href", "type"))
        .component("Destinations", object("Destinations").values(TEXT, "Destination"));
    root("QIFDocumentWrapper")
        .attributes(TEXT, "qifDocumentType")
        .component("QIFDocument", object("QIFDocument"));

    var parameter =
        object("Parameter")
            .attributes(TEXT, "identifier", "name", "units")
            .attributes(NUMBER, "minimum", "maximum", "nominal")
            .values(NUMBER, "Minimum", "Maximum", "Nominal")
            .values(TEXT, "Value");
    parameter.textField = "Value";
    var parameters = object("Parameters").component("Parameter", parameter, "identifier");
    var set =
        object("ParameterSet")
            .attributes(TEXT, "name")
            .component("Parameters", parameters)
            .component("Parameter", parameter, "identifier");
    root("ComponentConfigurationParameters")
        .component("ParameterSets", object("ParameterSets").component("ParameterSet", set, "name"))
        .component("ParameterSet", set, "name");
  }

  private void production() {
    var identifier =
        define("PartIdentifier", TEXT, NodeIds.BaseDataVariableType)
            .attributes(TEXT, "type", "stepIdRef")
            .attributes(TIME, "timestamp");
    var identifiers =
        object("PartIdentifiers")
            .component("Identifier", identifier, "type")
            .component("UniqueIdentifier", identifier, "type")
            .component("GroupIdentifier", identifier, "type");
    root("Part")
        .attributes(TEXT, "family", "drawing", "revision", "nativeId")
        .component("PartIdentifiers", identifiers);
    var customer =
        object("Customer")
            .attributes(TEXT, "customerId", "name")
            .values(TEXT, "Address", "Description");
    root("PartArchetype")
        .attributes(TEXT, "family", "drawing", "revision")
        .component("Customers", object("Customers").component("Customer", customer, "customerId"));

    var device = object("TargetDevice").attributes(TEXT, "deviceUuid");
    var ref = object("TargetRef").attributes(TEXT, "groupIdRef");
    var group =
        object("TargetGroup")
            .attributes(TEXT, "groupId")
            .component("TargetDevice", device, "deviceUuid")
            .component("TargetRef", ref, "groupIdRef");
    var table = object("TargetRequirementTable").attributes(TEXT, "requirementId");
    var targets =
        object("Targets")
            .component("TargetGroup", group, "groupId")
            .component("TargetDevice", device, "deviceUuid")
            .component("TargetRef", ref, "groupIdRef")
            .component("TargetRequirementTable", table, "requirementId");
    var activity =
        object("Activity")
            .attributes(TEXT, "activityId")
            .attributes(SIZE, "sequence")
            .attributes(INTEGER, "precedence")
            .attributes(FLAG, "optional")
            .values(TEXT, "Description");
    var activities =
        object("ActivityGroup")
            .attributes(TEXT, "activityGroupId", "name")
            .component("Activity", activity, "activityId");
    var step =
        object("ProcessStep")
            .attributes(TEXT, "stepId")
            .attributes(SIZE, "sequence")
            .attributes(FLAG, "optional")
            .values(TIME, "StartTime")
            .values(NUMBER, "Duration")
            .values(TEXT, "Description")
            .component(
                "ActivityGroups",
                object("ActivityGroups").component("ActivityGroup", activities, "activityGroupId"))
            .component("Targets", targets)
            .component("TargetDevice", device, "deviceUuid")
            .component("TargetGroup", group, "groupId")
            .component("TargetRef", ref, "groupIdRef")
            .component("TargetRequirementTable", table, "requirementId");
    var routing =
        object("Routing")
            .attributes(TEXT, "routingId")
            .attributes(INTEGER, "precedence")
            .component("ProcessStep", step, "stepId");
    root("Process")
        .attributes(TEXT, "revision")
        .component("Targets", targets)
        .component("Routing", routing);
    root("ProcessArchetype")
        .attributes(TEXT, "revision")
        .component("Targets", targets)
        .component("Routings", object("Routings").component("Routing", routing, "routingId"));

    var collaborator =
        object("Collaborator")
            .attributes(TEXT, "collaboratorId", "type", "collaboratorDeviceUuid", "requirementId")
            .attributes(FLAG, "optional")
            .component("Targets", targets);
    var collaborators =
        object("Collaborators").component("Collaborator", collaborator, "collaboratorId");
    var coordinator = object("Coordinator").component("Collaborator", collaborator);
    var task = root("Task").values(TEXT, "TaskState", "ParentTaskAssetId", "TaskArchetypeAssetId");
    var nested =
        object("SubTask")
            .attributes(TEXT, "assetId", "deviceUuid", "hash")
            .attributes(TIME, "timestamp")
            .values(TEXT, "TaskState", "ParentTaskAssetId", "TaskArchetypeAssetId");
    var subTasks = object("SubTasks").component("Task", nested, "assetId");
    task.component("SubTasks", subTasks);
    nested.component("SubTasks", subTasks);
    var subtask =
        define("SubTaskRef", TEXT, NodeIds.BaseDataVariableType)
            .attributes(INTEGER, "order")
            .attributes(FLAG, "parallel", "optional")
            .attributes(TEXT, "group");
    var archetype =
        root("TaskArchetype")
            .values(INTEGER, "Priority")
            .component("Targets", targets)
            .component(
                "SubTaskRefs", object("SubTaskRefs").component("SubTaskRef", subtask, "order"));
    for (var type : List.of(task, nested, archetype)) {
      type.values(TEXT, "TaskType")
          .component("Collaborators", collaborators)
          .component("Coordinator", coordinator)
          .component("Collaborator", collaborator, "collaboratorId");
    }
  }

  private Type root(String name) {
    Type type = define(name, null, base.id);
    assets.put(name, type);
    return type;
  }

  private Type object(String name) {
    return define(name, null, NodeIds.BaseObjectType);
  }

  private Type define(String name, AssetValue scalar, NodeId parent) {
    String label = "MT" + name + "Type";
    var id = nodes.id("type/" + label);
    var browse = nodes.local(label);
    var display = LocalizedText.english(label);
    var description = LocalizedText.NULL_VALUE;
    UaNode node =
        scalar == null
            ? new UaObjectTypeNode(nodes, id, browse, display, description, uint(0), uint(0), false)
            : new UaVariableTypeNode(
                nodes,
                id,
                browse,
                display,
                description,
                uint(0),
                uint(0),
                new DataValue(Variant.NULL_VALUE),
                scalar.dataType,
                -1,
                null,
                false);
    nodes.getNodeManager().addNode(node);
    nodes.link(parent, NodeIds.HasSubtype, id);
    Type type = new Type(id, scalar);
    types.put(name, type);
    return type;
  }

  private void declare(String name, Type type) {
    boolean measurements = name.equals("Measurements") || name.equals("PhysicalMeasurements");
    String path = type.id.getIdentifier().toString();
    type.attributes.forEach(
        (key, value) -> {
          String label = type.propertyName(key);
          var node =
              nodes.variable(
                  path + "/property/" + label,
                  nodes.local(label),
                  NodeIds.PropertyType,
                  value.dataType,
                  value.array());
          nodes.link(type.id, NodeIds.HasProperty, node.getNodeId());
          nodes.link(
              node.getNodeId(),
              NodeIds.HasModellingRule,
              type == base && REQUIRED.contains(key)
                  ? NodeIds.ModellingRule_Mandatory
                  : NodeIds.ModellingRule_Optional);
        });
    for (Field field : type.children.values()) {
      boolean placeholder = field.key != null || measurements;
      String child = path + "/" + field.name;
      var browse = nodes.local(placeholder ? "<" + field.name + ">" : field.name);
      var node =
          field.value == null
              ? nodes.object(child, browse, field.definition(), false)
              : nodes.variable(
                  child, browse, field.definition(), field.value.dataType, field.value.array());
      nodes.link(type.id, NodeIds.HasComponent, node.getNodeId());
      nodes.link(
          node.getNodeId(),
          NodeIds.HasModellingRule,
          placeholder ? NodeIds.ModellingRule_OptionalPlaceholder : NodeIds.ModellingRule_Optional);
    }
  }
}
