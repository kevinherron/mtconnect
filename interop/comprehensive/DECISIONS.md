# Mapping decisions for OPC 30070-1

These decisions explain how the binding handles conflicts between the
companion specification, the published NodeSet and native MTConnect.
Page and line references use OPC 30070-1 release 2.00 unless marked
otherwise. [The catalog](CATALOG.md) links the original publications.

The test names identify checks in the [full simulation](README.md#run-the-simulation).
[behavior.py](behavior.py) uses a private standalone server and controlled HTTP
responses. [cpp_transitions.py](cpp_transitions.py) drives the C++ agent.
Both run without Ignition.

## 1. Preserve SignificantDigits and leave ValuePrecision open

Section 9.3.7.1 p. 98 lines 2033–2034 calls for a conversion. Native 1.4 Part 2 §7.2.2.13 p. 61 counts significant digits. [UA Part 8 §5.3.1](https://reference.opcfoundation.org/specs/OPC-10000-8/5.3.1) interprets numeric ValuePrecision as a whole number of decimal places, possibly negative. Four significant digits imply four places for 0.1234 and zero places for 1234. Neither a fixed decimal scale nor a constant absolute step follows from the count alone.

[Metadata][metadata] exposes the native Int16 value. The controlled mill's temperature declares four digits. `Run.start` checks that the binding leaves ValuePrecision absent. This records the current policy. The requested conversion remains unresolved.

## 2. Resolve model identity from the XML namespace table

Tables 309 and 312 on pp. 200 and 202 use the suffix `/2.0/`. The embedded NamespaceMetadata object also says `/2.0/`. Both NamespaceUris and ModelUri in the published NodeSet use `http://opcfoundation.org/UA/MTConnect/v2/`.

[MtConnectNamespace][namespace] uses that URI. [Wire.resolve](wire.py) translates local indexes through the live namespace array. [Checks.model](verify.py) separately reads the embedded NamespaceUri at i=3632. Preserving the discrepancy avoids changing identifiers or silently rewriting the published object.

## 3. Place the last point at the observation time

Equation 2 in §8.5 p. 70 starts one interval early. Lines 1812–1813 and 1823–1825 identify the last reading as reverse index zero. Native 1.4 Part 3 p. 23 places the timestamp at completion.

[Observation.timeSeries][observation] computes each point independently as `T − (count − 1 − index) / Hz` seconds for a zero-based index. In `Run.samples`, the three notifications for 4, 5, 6 at 50 Hz must have source times T−40 ms, T−20 ms and T. The client compares each pair.

## 4. Use the published controlled event type and explicit indexes

Sections 8.4.5 and 9.3.5 mention MultiStateValueDiscreteType. Table 60 p. 94 and the XML specify MultiStateDiscreteType (UA i=2376) for MTControlledVocabEventType. [Reading][reading] publishes UInt32 with indexed EnumStrings, explicit EnumValues and companion ValueAsText.

[The sweep](enum_sweep.py) exercises each controlled class. InterfaceStateDataType at i=2234 has a hole at 3. NOT_READY and READY must decode to 4 and 5. [The edge cases](edge_cases.py) also check the unknown label FUTURE, which retains its text with Bad_OutOfRange.

## 5. Identify the measured source separately from the condition

Amendment 1 §9.4.1.1 p. 12 lines 350–351 identifies the measured item. Native 1.4 Part 2 §7.2.3.1 p. 64 supplies its ID in Source.

For the [mill](../mill/mill.xml), [Events][events] reports `temp` as DataItemId while SourceNode identifies the condition object `system`. Without a dataItemId on Source the binding falls back to the condition's own ID. The controlled source tests distinguish an explicit ID from an ambiguous name.

## 6. Keep the metadata on explicit Unavailable events

Amendment 1 Tables 12–13 pp. 4–5 and §9.4.1.1 p. 12 distinguish event content from retained state.

`Run.conditions` sends Unavailable W with text “Sensor unplugged”, severity string 7 and qualifier LOW. [Events][events] preserves supplied fields, copies the text to Message and Comment, disables the condition, clears Retain and reports Bad_NotConnected.

A coded Normal also keeps the outgoing code. An uncoded Normal clears all activations. A simulated disconnect in `Run.failure` disables both active conditions with Bad_NoCommunication and no borrowed message.

## 7. Refresh SampleRate for every series

Section 8.5 p. 69 lines 1771–1778 permits a fixed device rate or a rate per observation. Native 1.4 Part 3 §5.3.3 p. 27 requires the rate on the series observation. The controlled missing-rate case exercises the companion fallback.

[Reading][reading] owns the series property and publishes the effective rate before the points. `Run.samples` checks 25 Hz, the 50 Hz override and then the 100 Hz fallback. [Metadata][metadata] still handles static rates for other items.

## 8. Separate individual updates from subscription filtering

Sections 8.4.2 and 8.5 require individual updates. [UA Part 4 §7.10](https://reference.opcfoundation.org/specs/OPC-10000-4/7.10) governs their delivery.

`Run.filters` issues three identical DISCRETE blocks and three equal TIME_SERIES points, each followed by a different value. At zero sampling interval with a queue of 16, StatusValue delivers one copy and StatusValueTimestamp delivers all three with distinct times. A sampling-only queue of one reports its newest value when reporting resumes. The tests also cover disabling and re-enabling, and require the final point under periodic sampling. Periodic sampling can miss intermediate updates.

## 9. Preserve three coordinates and reject ambiguous series framing

Sections 8.3.3–8.3.4 pp. 35–37 and 9.3.16 p. 107 describe PATH_POSITION, MILLIMETER_3D and a three-Double structure. [Metadata][metadata] omits EURange for vectors. [Reading][reading] fills missing trailing coordinates with NaN. The controlled cases in [edge_cases.py](edge_cases.py) check a two-coordinate path and reject a fourth coordinate.

For newer units, ORIENTATION as a SAMPLE with DEGREE_3D uses the same structure and an extension unit ID of −1. ROTATION as an EVENT retains its string. The binding defines these mappings for newer units.

The scalar series rule counts individual numbers. The companion does not define framing for a series of triples. `Run.samples` sends six numbers with sampleCount 2 and expects Bad_DecodingError. Vector time series remain unsupported.

## 10. Separate asset events from the active inventory

Table 310 p. 201 makes AssetChanged and AssetRemoved optional. Table 56 p. 91 defines AssetId and AssetType. Section 8.2 p. 30 defers a full asset model. `Transitions.inventory` decodes events independently and compares active XML after adding, modifying, removing and re-adding a cutting tool and adding and removing raw material.

[AssetInventory][inventory] additionally publishes [typed active assets](../../docs/binding.md#structured-assets) and device HasMTReference links. The [asset model review](../../docs/asset-model.md) explains why the declarations use the project namespace.

`Transitions.tool_changes` browses EM-12 and checks the same monitored item's Double, source time and quality through 86 minutes, 72 minutes, removal and re-addition. The Python verifier derives the values from native XML and gives these extensions no published type credit.

The controlled offline replacement checks that EM-99 replaces EM-12. [The monitored removal tests](edge_cases.py) check invalidation and restoration at two sampling intervals. The catalog counts these as binding behavior and checks native component references separately.

[metadata]: ../../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect/Metadata.java
[namespace]: ../../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect/MtConnectNamespace.java
[reading]: ../../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect/Reading.java
[events]: ../../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect/Events.java
[inventory]: ../../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect/AssetInventory.java
[observation]: ../../mtconnect-client/src/main/java/com/kevinherron/mtconnect/Observation.java
