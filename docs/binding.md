# Embedding MTConnect in Eclipse Milo

Use this API when your application owns the HTTP clients and the Milo server.
To browse an existing server, start with [address space and identity](#address-space-and-identity).

Follow the [build setup](../README.md#build-and-test) and install the library with
`mise exec -- mvn -pl mtconnect-opc-ua -am clean install`. The module depends on
the native client, Milo's server SDK and the digitalpetri UA NodeSet loader.
Keep the host SDK aligned with the Milo
BOM in [the parent POM](../pom.xml).

```xml
<dependency>
  <groupId>com.kevinherron.mtconnect</groupId>
  <artifactId>mtconnect-opc-ua</artifactId>
  <version>1.0-SNAPSHOT</version>
</dependency>
```

## Lifecycle

Configure one binding per server. The following method takes a configured, unstarted
Milo server and a shutdown signal. The host supplies endpoint, trust, identity and
resource policies. This example uses the [C++ demo agent](../interop/README.md#test-three-live-agents)
and assumes the binding owns every condition on the server. Omit
`installConditionRefresh()` if another component handles refresh requests.

```java
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.opcua.mtconnect.MtConnectBinding;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;

class MachineServer {
  static void serve(OpcUaServer server, CountDownLatch stop) throws Exception {
    var uri = URI.create("http://127.0.0.1:15000/");
    try (var client = MtConnectClient.builder(uri).build();
         var binding = new MtConnectBinding(server)) {
      binding.startup();
      binding.installConditionRefresh();
      server.startup().get();

      binding.addAgent("cell-1", client, Duration.ofSeconds(1));
      stop.await();
    } finally {
      server.shutdown().get();
    }
  }
}
```

`startup()` loads the NodeSet, registers codecs and type constructors, and publishes
the instance namespace. Start the server before starting readers so the event factory
is available. `addAgent` starts background work and returns before synchronization.
Each ID must be nonblank and unique within the binding. Use
`binding.connectionState("cell-1")` to check synchronization. To stop one reader
and remove its nodes, call `binding.removeAgent("cell-1")`. Close the binding
before the clients and server.
The caller owns the clients, server and any injected HTTP infrastructure.

A running server also supports attachment. Call `startup()` on the binding and skip
the server startup call. The binding refreshes Milo's type trees on attach and detach.
A second binding cannot take over an active MTConnect model. Closing removes the
address space fragments and instance data. Milo 1.1.x retains namespace URI slots,
generated type constructors and codecs for the server lifetime or until replaced.

The optional `MtConnectBinding.AgentOptions` adds a second browse parent for the
same folder, an initializer for per-node filters and a predicate for event delivery.
The initializer also runs for rebuilt models and assets. The predicate receives the
subscriber's session for subtree events. An empty session means recipients are unknown,
including publication on the server-wide notifier. Hosts that restrict access should
set both the node filters and the event predicate.

**Condition refresh is a server-wide decision.**
Use `installConditionRefresh()` only when this binding owns all conditions on the server.
Call it once after binding startup and before adding agents. It replaces Milo's
ConditionType refresh handlers and restores the previous handlers on close. A host
with other condition producers should omit this call and coordinate its own refresh
handling. Live notifications work in either mode.

## Address space and identity

Resolve namespaces by URI in every session. The model URI is
`http://opcfoundation.org/UA/MTConnect/v2/` and the instance URI is
`urn:mtconnect:instances`. Public constants are `MtConnectNamespace.NAMESPACE_URI` and
`MtConnectBinding.NAMESPACE_URI`. `MtConnectNodeIds` provides ExpandedNodeIds for
the model. The generated classes describe UA structures, types and codecs. Browse
standard UA nodes and follow their type definitions and references to inspect instances.

Browse **Objects → MTConnectDevices → cell-1** for the example above. Each
agent folder holds [diagnostics](#agent-diagnostics), Assets
and one `MTDeviceType` instance per Device or Agent in the probe. Two agents can
report the same device UUID without sharing nodes. For example, the Mazak X
position on `cell-1` has the following ExpandedNodeId.

```text
nsu=urn:mtconnect:instances;s=agent/cell-1/device/Mazak/item/Xabs
```

* A device uses `agent/{id}/device/{uuid}`. Its components, compositions and items
  append `/component/{xmlId}`, `/composition/{xmlId}` and `/item/{xmlId}`, regardless
  of nesting. Assets use `agent/{id}/asset/{assetId}`. Properties append
  `/property/{name}`. Each segment uses UTF-8 Java form encoding with spaces as
  `%20`. For encoded segments over 512 characters the segment becomes `~` followed
  by a SHA-256 hex digest of the original UTF-8 text. This bounds long alarm IDs.
* IDs survive reconnects, component moves and display name changes. Keep agent IDs
  and upstream UUIDs stable. A missing UUID falls back to the XML ID in the probe.
  Observation lookup uses the DeviceStream UUID and dataItemId. A new identity
  means a new node. Re-browse after a model change.
* Components and Compositions use Organizes. Data items use HasComponent. The
  binding resolves forward references after constructing the whole device, including
  HasMTReference, HasMTSource and HasMTComposition. Unresolved targets stay absent.
  Server → Device → Component uses HasNotifier. Event sources link with HasEventSource.
  HasCondition relates the source item, or its parent when unspecified, to MTConditionType.
* The NodeSet determines standard classes, parents, enums and numeric identifiers.
  Additional component, class and subclass types derive from the matching companion
  base type. Their string IDs include the vendor URI. Vendor-qualified component
  names use a registered namespace index. Dynamic types and namespaces live for
  the server lifetime. A binding limits vendor registrations to 1,024 and extension
  types to 16,384. Exhaustion fails synchronization instead of reusing a type.

## Agent diagnostics

All of these properties belong to the instance namespace.

| Property | Meaning |
| --- | --- |
| Connected | True after a coherent probe and current have been applied. False at startup and while resynchronizing. |
| SchemaVersion | Schema suffix from the last synchronized probe namespace. Empty for unqualified XML. |
| InstanceId | Last synchronized agent instance as UInt64. Retained offline for diagnosis. |
| NextSequence | UInt64 cursor after the most recent applied current or sample. Bad_NoCommunication while offline. |
| LastContact | Local UTC time of the last successful current or sample. Retained across outages. |
| AssetCount | Number of active entries in the last complete inventory. Its quality can go bad while observation service continues. |

## Values and quality

| Source | UA representation |
| --- | --- |
| SAMPLE | MTSampleType with a Double. Tables 10–11 supply EUInformation. An unknown unit keeps the original label and unit ID −1. Both bounds are required for EURange. |
| PATH_POSITION or a three-dimensional unit | MTThreeSpaceSampleType with ThreeSpaceSampleDataType. Missing trailing coordinates use NaN. EngineeringUnits is in the companion namespace for this type. |
| TIME_SERIES | Scalar points applied in chronological order, with the final source timestamp equal to the observation timestamp. Duration is in milliseconds. SampleRate follows a series observation when present and falls back to the probe. A series without a valid reading reports bad quality for its dynamic properties. |
| Numeric event | MTNumericEventType. BlockCount, LineNumber and PartCount use Int32. Other numbers use Double. |
| Controlled vocabulary | UInt32 from the NodeSet enum definition. EnumStrings preserves holes. EnumValues gives explicit numbers. ValueAsText preserves the source string even when the value is outside the known range. |
| String or extended event | MTStringEventType. Newer DATA_SET and TABLE items expose a complete XML Entries string after merging changes, removals and resets. |
| MESSAGE | MessageDataType on MTMessageType plus MTMessageEventType with native code and text. |
| Asset change, removal or addition | AssetEventDataType on MTAssetEventType. If the native type is missing, the cached inventory supplies it when possible. An unresolved type uses an empty string and Uncertain quality. |

Normal observations use the source timestamp and a local server timestamp. A reset
sets the SemanticsChanged bit and updates ResetTriggeredReason. A missing item in
a new snapshot reports Bad_WaitingForInitialData. A single valid controlled-vocabulary
constraint can supply a static Uncertain_SubstituteValue without an observation.
Explicit UNAVAILABLE maps to Bad_NotConnected. Invalid numeric input maps to
Bad_DecodingError, an unknown enumeration to Bad_OutOfRange and a category mismatch
to Bad_TypeMismatch. Native INVALID quality maps to Bad_SensorFailure.
QUESTIONABLE and UNVERIFIABLE map to Uncertain. These newer quality mappings are
implementation policies.

Request a sampling interval of zero and a queue large enough for the expected burst
to see individual time-series points. The binding samples value changes through Milo
in the session context. Nonzero intervals use Milo's periodic SubscriptionModel and
can combine multiple updates. Standard UA filters and queue limits still apply.

The published subclass names for JOG and USEABLE are JobSubClassType and
UasbleSubClassType. Native tokens remain unchanged on MTSubTypeName. Calibration
dates without a time use midnight at the stated offset or midnight UTC if
unspecified.

## Conditions and events

Subscribe to Server or a device or component subtree. The alarm source is an
MTConditionType object. The notification uses MTConditionEventType. Each activation
key is the native conditionId, falling back to nativeCode and then to message text.
The ConditionId is the source NodeId plus `/condition/{key}`. Each transition receives a
new EventId and uses a null BranchId. Warning and Fault retain the condition at
severity 500 and 1000. A coded Normal clears that key. An uncoded Normal clears all
active keys for that source at severity zero. The binding limits a source to 4,096
simultaneous activations.

The event's DataItemId identifies the measured item when Source provides a
dataItemId. Otherwise it identifies the condition itself. SourceNode always
identifies the condition object. An explicit Unavailable preserves the incoming
text, code, severity and qualifier on the outgoing disabled notification with
Bad_NotConnected. If Unavailable identifies one activation, the binding disables
that activation first. It then disables the remaining activations with empty text
and no native attributes. A coded Normal also retains its supplied code on the event.

The local State and ActiveCodes properties give data-change clients a summary.
An unavailable source disables outstanding activations. A lost agent disables them
with Bad_NoCommunication. A model replacement retires old activations before applying
the new snapshot. A missing activation inferred from a fresh snapshot uses the
snapshot time and empty text. These are recovery policies. Events are transient.
There is no acknowledgement workflow or event history. The optional Part 9 refresh
handlers bracket retained events with RefreshStart and RefreshEnd, respect the
calling session and monitored subtree, and preserve original IDs and times.

## Recovery and extensions

The default polling interval is one second. The [client follower](client.md) drains
the sample buffer without waiting between full pages. On a restart, transport failure
or continuity error, Connected becomes false and dynamic values lose good quality.
The reader probes again and re-establishes current state. It cannot reconstruct
observations lost to an overrun. There is no age-only expiry for an unchanged value.
The agent's successful responses and cursor establish connectivity. A changed
probe is built separately and installed by stable ID. Concurrent browse calls can
span two model generations. A removed item reports Bad_NodeIdUnknown to subscribers.

The agent folder, Connected, condition summary properties, Declaration XML on devices
and items, configuration XML and the browsable inventory are implementation extensions.

## Assets

Assets store full native XML, identity and optional device and hash metadata.
An asset with a known device UUID also receives a HasMTReference from that device.
Inventory refresh runs independently after synchronization, on asset events and every
30 seconds. It requests the advertised capacity up to 100,000 records, or 1,024
when capacity is unknown. A response smaller than its declared total cannot prove
removal. The binding rejects that update and marks the previous inventory XML bad.
Missing counts make truncation harder to detect. Large inventories can also exceed
the configured HTTP document limit. Increase it only after considering memory usage.
