# MTConnect and OPC UA coverage

The XML version an agent serves and the version of the OPC UA companion model
are independent. The [Java client](client.md#native-specification-coverage)
can read newer MTConnect documents even when the [binding](binding.md) has
no published type for a particular field. Device and data item declaration XML
remains available for those fields.

## Native MTConnect

| Scope | Support | Limits |
| --- | --- | --- |
| HTTP queries | Probe, current, sample and assets. Device, XPath and sequence filters depend on the operation. | Agents differ in which filters they implement. The client does not negotiate versions. |
| Streaming | Multipart current and sample streams, heartbeat, legacy frequency and automatic recovery for followers. | Each part needs a Content-Length. Continuity checks require an unfiltered feed. Recovery cannot restore observations lost to a buffer overrun. |
| Device model | Devices, components, data items, references, compositions and qualified vendor extensions. | Specialized configurations remain accessible as XML. |
| Observations | Samples, events and conditions, including discrete values, scalar time series, data sets and tables. | The parser checks required fields but does not validate every XSD restriction or vocabulary. |
| Assets | Lookup, identity, lifecycle notifications and full asset XML. | Specialized asset types use the XML tree. A partial response cannot establish removal. |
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
| Condition branches | Superseded | Apply Amendment 1 with a distinct ConditionId per activation and a null BranchId. |
| Three-space sample | Mandatory | Publish three coordinates using `MTThreeSpaceSampleType` and `ThreeSpaceSampleDataType`. |
| Class and subclass references | Mandatory | Resolve probe types and subtypes through `HasMTClassType` and `HasMTSubClassType`. |
| Metadata | Mandatory | Expose typed properties, constraints, filters, compositions, source links, descriptions and sensor channels. |
| Engineering units | Mandatory | Apply Tables 10 and 11 for unit codes, labels and descriptions. Publish EURange for bounded scalar values. |

## Known limits and interpretation

* **Precision.** The binding preserves `SignificantDigits`. It leaves `ValuePrecision`
  unset because a significant-digit count alone cannot determine decimal places.
* **Time series.** The final point uses the observation timestamp. Earlier points
  count back at the effective sample rate. A series of coordinate triples has
  no defined framing and returns `Bad_DecodingError`.
* **Namespaces.** Use the NodeSet model URI ending in `/v2/` to resolve identifiers.
  The published namespace metadata retains its `/2.0/` spelling.
* **Events.** Controlled vocabulary variables follow the NodeSet's
  `MultiStateDiscreteType`.
