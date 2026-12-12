# MTConnect and OPC UA coverage

The XML version an agent serves and the version of the OPC UA companion model
are independent. The [Java client](client.md#native-specification-coverage)
can read newer MTConnect documents even when the [binding](binding.md) has
no published type for a particular field. Device and data item declaration XML
remains available for those fields. See [native support](#native-mtconnect),
[companion requirements](#opc-30070-1-server), [structured assets](#asset-mapping)
and [known limits](#known-limits-and-interpretation).

## Native MTConnect

| Scope | Support | Limits |
| --- | --- | --- |
| HTTP queries | Probe, current, sample and assets. Device, XPath and sequence filters depend on the operation. | Agents differ in which filters they implement. The client does not negotiate versions. |
| Streaming | Multipart current and sample streams, heartbeat, legacy frequency and automatic recovery for followers. | Each part needs a Content-Length. Continuity checks require an unfiltered feed. Recovery cannot restore observations lost to a buffer overrun. |
| Device model | Devices, components, data items, references, compositions and qualified vendor extensions. | Specialized configurations remain accessible as XML. |
| Observations | Samples, events and conditions, including discrete values, scalar time series, data sets and tables. | The parser checks required fields but does not validate every XSD restriction or vocabulary. |
| Assets | Lookup, identity, lifecycle notifications and full asset XML. | The native client retains the XML tree. The [shared UA binding](#asset-mapping) projects its fields. A partial response cannot establish removal. |
| Interfaces | Components and observations expose equipment state. | No equipment commands or write-back. |

## OPC 30070-1 server

The mapping follows [release 2.00 and errata 2.00.01](https://opcfoundation.org/developer-tools/documents/view/211),
[Amendment 1](https://opcfoundation.org/developer-tools/documents/view/210)
and the [bundled NodeSet](../mtconnect-opc-ua/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml).
The table follows the server conformance units in Table 310. The level describes
the specification requirement. The project makes no certification claim.

| Conformance unit | Level | Behavior |
| --- | --- | --- |
| Base functionality | Mandatory | Load published types and codecs, resolve namespace indexes by URI and create instances from the agent model. |
| Availability | Mandatory | Use the published availability enum. An explicit `UNAVAILABLE` produces `Bad_NotConnected`. |
| Device | Mandatory | Create an `MTDeviceType` per device, including the Agent device when present. The agent folder remains browsable while disconnected. |
| AssetChanged and AssetRemoved | Optional | Emit `MTAssetEventType` with `AssetEventDataType`. The browsable inventory is an extension. |
| Message | Mandatory | Expose the last `MessageDataType` value and emit `MTMessageEventType` from the variable. |
| Condition | Mandatory | Track simultaneous activations by ConditionId. Publish severity, state, quality and retention. The standalone server supports condition refresh. |
| Condition branches | Optional, superseded | Apply Amendment 1 with a distinct ConditionId per activation and a null BranchId. |
| Three-space sample | Mandatory | Publish three coordinates using `MTThreeSpaceSampleType` and `ThreeSpaceSampleDataType`. |
| Class and subclass references | Mandatory | Resolve probe types and subtypes through `HasMTClassType` and `HasMTSubClassType`. |
| Metadata | Mandatory | Expose typed properties, constraints, filters, compositions, source links, descriptions and sensor channels. |
| Engineering units | Mandatory | Apply Tables 10 and 11 for unit codes, labels and descriptions. Publish EURange for bounded scalar values. |

The [mapping suite](../interop/comprehensive/README.md) scores selected
requirements independently of the conformance levels above. A passing run
can include ambiguous requirements and unsupported cases. For example, the
binding publishes `SignificantDigits` but cannot infer `ValuePrecision` from
it. See [how to interpret a run](../interop/comprehensive/CATALOG.md#reading-a-run).

## Asset mapping

The [structured inventory](binding.md#structured-assets) is a project extension.
[Model sources and version differences](asset-model.md) cover the 2.8 normative
model, 2.7 XML schema, earlier releases and deployed agent behavior. Every
standard asset below has an ObjectType named `MT` + native name + `Type`.
Field names below follow XML. The binding capitalizes standard attribute names
for Properties and uses String for identifiers, free text and vocabulary
tokens unless indicated. It does not synthesize missing optional fields.

The last column distinguishes in-memory JUnit tests, a Milo client over
loopback TCP and the independent Python OPC UA checks. Each covers selected
fields in that row. The [test details](#asset-verification) describe their scope.

| Native scope | UA representation | Verification |
| --- | --- | --- |
| All assets | AssetId, AssetType, Timestamp (DateTime), DeviceUuid, Hash, Xml, Description, Model, SerialNumber, Station, Manufacturers (String array split on commas), Removed (Boolean when present). The inventory omits removed assets. | JUnit, TCP, Python |
| CuttingTool, CuttingToolArchetype | ToolId, CuttingToolDefinition with Format and content, LifeCycle. A tool can carry CuttingToolArchetypeReference with Source and a local HasMTReference. | JUnit for both, TCP and Python for tools |
| LifeCycle | CutterStatus (String array), ReconditionCount and MaximumCount (UInt32), ProgramToolGroup, ProgramToolNumber, ConnectionCodeMachineSide, Location, ToolLife, ProcessSpindleSpeed (rpm), ProcessFeedRate (mm/s), CuttingItems, Measurements. Location has Type, signed Int32 overlaps, Turret, ToolMagazine, ToolRack, ToolBar and AutomaticToolChanger. | JUnit, Python |
| CuttingItems and CuttingItem | Count (UInt32), Indices, ItemId, Grade, Manufacturers (String array), Description, Locus, CutterStatus, ProgramToolGroup, ProgramToolNumber, ItemLife and Measurements. A range of indices describes one item entry. | JUnit, Python |
| ToolLife, legacy CuttingToolLife and ItemLife | MTToolLifeType (Double), Type, CountDirection, Initial, Limit, Warning (last three Double). Minutes and wear use minutes and millimeters respectively. PART_COUNT is unitless. | JUnit, TCP, Python including Publish |
| Tool and item measurements | MTMeasurementType (Double), Code, Units, NativeUnits, SignificantDigits (Int32), Minimum, Maximum, Nominal (Double). Standard geometry uses mm, angles and orientation use degrees, tool Weight uses grams. Includes the earlier spellings of IncribedCircleDiameter and CuttingReferencePoiint. | JUnit and recorded Mazak tools over UA |
| RawMaterial | Name, ContainerType, ProcessKind, Form, HasMaterial (Boolean), ManufacturingDate, FirstUseDate, LastUseDate (DateTime). Initial and current volumes (Double, mm³), dimensions (Double array, one to three mm values), quantities (UInt32). Material has ID, name, type, lot, manufacturer, date and codes. | JUnit, Python for Form |
| FileArchetype, File | Name, MediaType, ApplicationCategory, ApplicationType, FileProperties by name, FileComments by timestamp (DateTime). File adds Size (UInt64 bytes), VersionId, State, FileLocation with Href and qualified XLink attributes, Signature, PublicKey, Destinations, CreationTime and ModificationTime (DateTime). No file transfer. | JUnit |
| QIFDocumentWrapper | QifDocumentType and QIFDocument Object. Project the embedded document generically without assigning QIF-specific types. | JUnit |
| ComponentConfigurationParameters | ParameterSets by name, Parameters by identifier, name, units and String Value. Minimum, Maximum and Nominal are Double. Attribute encodings use MinimumAttribute, MaximumAttribute and NominalAttribute to distinguish them from elements. | JUnit for both agent and XSD layouts |
| Fixture, Pallet | IDs, numbers (Int32), pallet Type, ClampingMethod, MountingMethod, manufacture, calibration and inspection dates (DateTime). Weight, Height, Width, Length, Swing and Loaded variants use Double with reported units. | JUnit |
| Part, PartArchetype | Family, Drawing, Revision. Part adds NativeId, part, unique and group identifiers with type, step reference and timestamp (DateTime). Archetypes group customers with ID, name, address and description. | JUnit |
| Process, ProcessArchetype | Revision, targets, routing or routings, steps, activity groups and activities. IDs, precedence (Int32), sequence (UInt64), optional flags (Boolean), StartTime (DateTime), Duration (Double). Target requirement entries and cells use generic mapping. | JUnit |
| Task, TaskArchetype | TaskType, collaborators and coordinator. TaskState, parent and archetype IDs and nested tasks on Task. Priority (Int32), targets and subtask references with group, order (Int32), parallel and optional flags (Boolean) on the archetype. | JUnit |
| Unknown assets, Configuration and nested extensions | MTAssetType for unknown roots. Recursively map Objects, leaf String Variables and qualified attribute Properties. Keep direct mixed text, repeats and empty elements. No lexical numeric inference. | JUnit for collisions, changes of shape, identity and cleanup |
| XML-only detail | Interleaving of mixed content, content omitted by [expansion limits](binding.md#resource-limits) and original lexical forms of converted values remain in Xml. No second serialized copy of QIF or tool definitions. | JUnit and XML fingerprint comparisons |

Explicit `units` override measurement defaults. The binding maps known units
to namespace-zero `EngineeringUnits` (EUInformation) and retains any unknown
label with unit ID −1. A valid pair of increasing minimum and maximum values
adds `EURange`. A missing reading with a nominal value reports `Bad_NoData`.
Dates without time use midnight UTC. See the
[declarations](../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect/AssetModel.java)
for the complete measurement vocabulary.

### Asset verification

[AssetInventoryTest](../mtconnect-opc-ua/src/test/java/com/kevinherron/opcua/mtconnect/AssetInventoryTest.java)
uses native XML and Milo in memory. [ServerIT](../mtconnect-server/src/test/java/com/kevinherron/mtconnect/server/ServerIT.java)
uses a loopback HTTP source and Milo TCP client for read-only access, monitored
changes, partial inventory, agent failure, restart, removal and re-addition.
The [independent Python client](../interop/comprehensive/VERIFIER.md) compares
native XML with the standalone server and tests a retained EM-12 subscription
in the [isolated simulation](../interop/comprehensive/README.md). Two further
standalone replays checked all 66 tools in each of the 2.0 fixture and the 2.3
demo capture, including both directions of the device references.

On a separate Ignition 8.3.11 Gateway with Milo 1.1.7, Quick Client browsed
and subscribed to the mill's EM-12 counter. The read-only verifier passed
1,828 comparisons on the held mill. An external client also verified the
Double type, engineering units, thresholds, rejection of an anonymous write,
source timestamps and quality transitions through modification, removal,
re-addition, HTTP failure and recovery on one monitored item. This Gateway
check covered one simulated tool. It did not exercise Designer, history,
alarming or the entire standalone simulation.

The [Docker Gateway suite](gateway-tests.md) also checks the packaged driver
with real OPC tags, external monitored items and the six C++ stations.
It reuses the controlled two-source workload and independent mapping,
vocabulary, subscription and transition checks. Ignition owns its server-wide
ConditionRefresh handlers. Refresh replay and the associated part of the
condition identity rule are verified only on the standalone host.
Gateway permission checks include a stationary zero-interval item when
inherited device read access changes.

## Known limits and interpretation

* **Precision.** The binding preserves `SignificantDigits`. It leaves `ValuePrecision`
  unset because a significant-digit count alone cannot determine decimal places.
* **Time series.** The final point uses the observation timestamp. Earlier points
  count back at the effective sample rate. A series of coordinate triples has
  no defined framing and returns `Bad_DecodingError`.
* **Namespaces.** Use the NodeSet model URI ending in `/v2/` to resolve identifiers.
  The published namespace metadata retains its `/2.0/` spelling.
* **Inventory.** The binding requests a single page of at most 100,000 assets.
  An incomplete response can leave asset values with bad quality even when
  observations are current. See [inventory refresh](binding.md#refresh-and-quality)
  and [field limits](binding.md#resource-limits).
* **Events.** Controlled vocabulary variables follow the NodeSet's
  `MultiStateDiscreteType`. The [Ignition driver](ignition.md#browse-and-monitor)
  leaves server-wide condition refresh to the host. Neither application provides
  alarm acknowledgement or history.

See the [mapping decisions](../interop/comprehensive/DECISIONS.md) for examples
and the [catalog](../interop/comprehensive/CATALOG.md) for discrepancies in
published classes and enum labels.

## How to check a mapping

Run the [build and fixture tests](../README.md#build-and-test) for parser,
model and server regressions. Use the [read-only verifier](../interop/comprehensive/VERIFIER.md)
to compare a stationary agent with either host. The [isolated simulation](../interop/comprehensive/README.md)
also checks subscriptions, changing assets and recovery. Its
[coverage checks](../interop/comprehensive/CATALOG.md#detect-regressions)
distinguish a published type from a live instance and a matching observation.
