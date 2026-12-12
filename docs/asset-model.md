# MTConnect asset model and OPC UA scope

OPC 30070-1 defines asset events. The [binding](binding.md#structured-assets)
adds a browsable inventory in the project namespace. Use the
[coverage matrix](coverage.md#asset-mapping) to check which fields you can
read. This note compares the sources used to design that mapping, reviewed
on December 11, 2026.

## Published OPC UA models

[OPC 30070-1, release 2.00](https://opcfoundation.org/developer-tools/documents/view/211)
§8.2, pp. 30–31 defers the contents of assets to a subsequent specification.
§9.3.1, Table 56 defines the asset ID and type in an event. Table 310 covers
the optional change and removal conformance units. Neither errata 2.00.01 nor
[Amendment 1](https://opcfoundation.org/developer-tools/documents/view/210)
adds asset bodies. At the time of review, the Foundation's entry for
[OPC 30070-2, MTConnect Asset Model](https://opcfoundation.org/developer-tools/documents/view/212)
showed no released version. The [published NodeSet](https://github.com/OPCFoundation/UA-Nodeset/tree/latest/MTConnect)
contains the event model and no corresponding asset ObjectTypes.

Other specifications inform the design but have different contracts.

* [OPC 10000-110 §1](https://reference.opcfoundation.org/specs/OPC-10000-110/1)
  covers common asset management concepts. It leaves the domain model open.
* [OPC 40501-1 §8.5.4](https://reference.opcfoundation.org/specs/OPC-40501-1/8.5.4)
  requires a numeric control identifier, its interpretation and a locked
  state. A tool's MTConnect identifiers and status do not supply these
  reliably. [§11.1](https://reference.opcfoundation.org/specs/OPC-40501-1/11.1)
  also requires a specific life indication, units and counting direction.
* [OPC 40504-1 §1](https://reference.opcfoundation.org/specs/OPC-40504-1/1)
  addresses cutting tool manufacturing and measuring machines, job management
  and file exchange. It does not specify an MTConnect inventory projection.
* [OPC 10000-20 §4.2](https://reference.opcfoundation.org/specs/OPC-10000-20/4.2)
  requires file transfer methods. An MTConnect file describes a resource
  and its location. It grants no access to the bytes.
* [OPC 10000-8 §5.3.2](https://reference.opcfoundation.org/specs/OPC-10000-8/5.3.2)
  makes `EURange` optional on `BaseAnalogType` and mandatory on
  `AnalogItemType`. A nominal diameter or a warning threshold alone cannot
  establish a range.

## Native definitions

The [model portal](https://model.mtconnect.org/) listed 2.8 as current at
the time of review.
The normative [SysML XMI](https://model.mtconnect.org/Version2.8/MTConnectSysMLModel_V2.8.xml)
has 15 concrete asset types under [Asset Information Model](https://model.mtconnect.org/Version2.8/AssetInformationModel/).
`Asset`, `PhysicalAsset` and `AbstractFile` are abstract. Section numbers below
refer to [Part 4, version 2.5](https://docs.mtconnect.org/MBSD_MTConnect_Part_4_2-5-0.pdf),
the latest Part 4 then available in the [PDF archive](https://docs.mtconnect.org/).
The linked 2.8 packages cover later additions.

Every [Asset](https://model.mtconnect.org/Version2.8/AssetInformationModel/Asset/)
has an `assetId` and modification `timestamp`. The optional `deviceUuid`
references the supplying device. The association can change during an
asset's lifetime. Other fields include the removal flag, hash, description,
manufacturers, model, serial number, station and configuration.

### Cutting tools

* **Identity (§4.1).** `CuttingTool` describes an assembly in use.
  `CuttingToolArchetype` describes catalog geometry and nominal values.
  `toolId` identifies a class and `serialNumber` identifies an assembly.
  Neither establishes an archetype link. The optional
  [CuttingToolArchetypeReference](https://model.mtconnect.org/Version2.8/AssetInformationModel/CuttingTool/CuttingToolArchetypeReference/)
  carries the archetype asset ID as text and may supply a source URL.
  The standard deprecated `CuttingToolDefinition` for tools in 1.3 and for
  archetypes in 2.1. Its `format` can indicate XML, EXPRESS or free text.
* **Lifecycle (§4.2).** Each tool or archetype has at most one lifecycle.
  A tool can report multiple statuses together. A location has a type,
  a string position, integer overlaps and equipment identifiers for a turret,
  magazine, rack, bar or automatic changer. Program tool number, group and
  machine-side connection code are strings. Recondition count and maximum
  count are integers. Spindle speed (rpm) and feed rate (mm/s) may supply
  minimum, maximum or nominal constraints without a current value.
* **Cutting items (§4.3).** `CuttingItems` groups items and reports their
  count. The XML `indices` attribute may represent a set such as `1-4,6,9`.
  It identifies one entry. Expanding it would duplicate readings. Each item
  can carry its own ID, grade, comma-separated manufacturers, description,
  locus, program group, statuses, counters and measurements.
* **Life (§§4.2.2 and 4.3.3).** Each assembly and each item has zero to three
  counters, respectively `ToolLife` and `ItemLife`. Each carries a floating
  value, type, direction (`UP` or `DOWN`) and optional initial, warning and
  limit values. `MINUTES` measures time, `PART_COUNT` counts parts and `WEAR`
  measures a millimeter offset from nominal.
* **Measurements (§§4.2.8, 4.4 and 4.5).** Assembly and item measurements
  repeat independently. Each can carry code, significant digits, units,
  original units and floating minimum, maximum and nominal values. The
  tooling defaults are grams for weight and degrees for drive, point,
  cutting-edge, lead and step-included angles and tool orientation.
  Other standard tooling dimensions use millimeters. Codes such as `DCx`
  allow several dimensions of the same kind.

### Other asset families

| Native type | Content and cardinality |
| --- | --- |
| FileArchetype, File (§5) | Both carry name, media type, application category and type, repeated named properties and timestamped comments. File adds byte size, version ID, state, location, creation time, optional modification time, signature and public key, and zero or more device destinations. |
| RawMaterial (§6) | Form, container and process metadata, optional Boolean availability, manufacturing and use times, initial and current volumes (mm³), dimensions (up to three values in mm) and integer quantities. One optional Material holds ID, name, type, lot, manufacturer, date and codes. |
| QIFDocumentWrapper (§7) | One QIFDocument and optional document type. The embedded quality document has its own vocabulary. |
| ComponentConfigurationParameters (§8) | One or more sets each contain one or more parameters with identifier, name, string value and optional units and numeric limits or nominal value. |
| Fixture, Pallet (§§9–10) | Optional ID, integer number, clamping and mounting methods, pallet type and four lifecycle dates. Physical measurements include weight, height, width, length and swing, each with a loaded variant. |
| [Part, PartArchetype](https://model.mtconnect.org/Version2.8/AssetInformationModel/Part/) | Revision, optional family and drawing. Part adds a native ID and repeated unique or group identifiers with type, timestamp and optional step reference. An archetype may list customers. |
| [Process, ProcessArchetype](https://model.mtconnect.org/Version2.8/AssetInformationModel/Process/) | Revision and targets. Process has one routing, an archetype one or more. Each has one or more identified steps with optional sequence, start time, duration, targets and activity groups. Each group holds one or more activities. |
| [Task, TaskArchetype](https://model.mtconnect.org/Version2.8/AssetInformationModel/Task/) | Task type, one coordinator and one or more collaborators. Task adds state, optional parent asset ID and nested subtasks. An archetype may specify priority, targets and ordered subtask references with grouping and parallel or optional execution flags. |

## Version and implementation differences

The [XML schema index](https://schemas.mtconnect.org/) covered versions through
[2.7](https://schemas.mtconnect.org/schemas/MTConnectAssets_2.7.xsd).
The [2.8 JSON schema](https://github.com/mtconnect/schema/blob/4a151f862ac1ea677a81ea508e4d23ba9e84c1c4/MTConnectAssets_2.8.schema.json)
is a separate serialization. An XML version alone cannot determine which
fields an agent will supply.

* XML 1.2 defined cutting tools. 1.3 added archetypes and removal, and 1.7
  added files. [Version 1.8](https://model.mtconnect.org/Version2.8/Changes/Version1.8/)
  introduced raw materials and QIF wrappers, but the XML schema first
  includes them as asset substitutions in 2.2 alongside configuration
  parameters. 2.5 added fixtures and pallets. [2.6](https://model.mtconnect.org/Version2.8/Changes/Version2.6/)
  introduced `AssetAdded`. [2.7](https://model.mtconnect.org/Version2.8/Changes/Version2.7/)
  added the part, process and task families.
* The 2.7 XML schema requires a device UUID and omits `hash` on `AssetType`.
  The 2.8 model makes both optional. The 2.7 schema defines a type for the
  archetype reference but omits the element from `CuttingToolType`.
* The [1.2 schema](https://schemas.mtconnect.org/schemas/MTConnectAssets_1.2.xsd)
  spells `CuttingReferencePoint` as `CuttingReferencePoiint`. Part 4 §4.5.7
  and the 2.8 model both use the spelling `IncribedCircleDiameter`.
  The 2.7 schema still includes `InclinationAngle` but omits the 2.8
  model's `ChamferFlatLength`, `ChamferWidth` and `InsertWidth`.
* §§4.2.2–4.2.4 reserve tool life, location and the current recondition count
  for a tool in use. The XML archetype lifecycle nevertheless allows
  `CuttingToolLife`. The [C++ agent](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/asset/cutting_tool.cpp)
  accepts `ToolLife` with an optional value there. A missing value need
  not mean zero.
* The XML schema specifies three coordinates per raw dimension.
  The [C++ agent](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/asset/raw_material.cpp)
  accepts a scalar. Its [configuration parameters](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/asset/component_configuration_parameters.cpp)
  use text and limit attributes where the XSD specifies child elements.
* The [2.0 capture](../mtconnect-client/src/test/resources/MTConnectAssets_2.0.xml)
  and the [demo agent](../interop/compose.yaml) illustrate the need for
  separate scopes. Okuma reports three assembly counters. Mazak supplies
  cutting item counters and dimensions without explicit units. The demo
  agent running 2.8.0.7 served both in an MTConnectAssets 2.3 document.
