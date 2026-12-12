"""OPC 30070-1 expectations from native XML, published types and host policies.

The input to this module is independent of both the UA connection and Java.
Names and references come from §§8.3, 9 and the amendments. Instance NodeIds,
diagnostics, vendor classes, inventory and modern representations are policies
documented in docs/binding.md. Do not infer expected values from a UA response.
"""

import math
import struct
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import UTC, datetime
from hashlib import sha256
from io import BytesIO
from urllib.parse import quote_plus
from xml.etree import ElementTree as ET

INSTANCES = "urn:mtconnect:instances"
CEFACT = "http://www.opcfoundation.org/UA/units/un/cefact"


def local(node):
    return node.tag.rsplit("}", 1)[-1]


def uri(node):
    return node.tag[1:].split("}")[0] if node.tag.startswith("{") else ""


def segment(value):
    escaped = quote_plus(value, safe="*").replace("+", "%20").replace("~", "%7E")
    return escaped if len(escaped) <= 512 else "~" + sha256(value.encode()).hexdigest()


def pascal(token):
    return "".join(
        word if word == "PH" else word.capitalize()
        for word in token.split(":")[-1].split("_")
    )


def labels(nodes, title):
    """§8.3.2–3 qualify duplicates among siblings, always qualify axes."""
    names = {node: title(node) for node in nodes}
    counts = Counter(names.values())
    for node, name in names.items():
        if counts[name] > 1 or local(node) in ("Linear", "Rotary"):
            name += "[" + (node.get("name") or node.attrib["id"]) + "]"
        yield node, name


def item_name(item, compositions):
    a = item.attrib
    return "".join(
        map(
            pascal,
            [
                a.get("statistic", ""),
                compositions.get(a.get("compositionId"), ""),
                a.get("subType", ""),
                a["type"],
                a["representation"]
                if a.get("representation", "VALUE") != "VALUE"
                else "",
                "CONDITION" if a["category"] == "CONDITION" else "",
            ],
        )
    )


class Vocabulary:
    """Look up native tokens by their published groups and enum definitions."""

    def __init__(self, catalog):
        self.uri = catalog["uri"]
        self.version = catalog["version"]
        self.units = catalog["units"]
        self.nodes = {n["id"]: n for n in catalog["nodes"]}
        self.types = {
            n["name"]: n for n in self.nodes.values() if n["kind"].endswith("Type")
        }
        self.classes = {}
        self.subclasses = {}
        for node in self.nodes.values():
            group = node.get("group")
            if group == "subclass":
                self.subclasses[node["token"]] = node
            elif group in ("controlled", "numeric", "string", "sample", "condition"):
                self.classes[node["token"]] = node

    def fields(self, type_id):
        return {f["name"]: f["value"] for f in self.nodes[type_id]["fields"]}

    def shape(self, item):
        a = item.attrib
        token = a["type"]
        if a["category"] == "CONDITION":
            return "MTConditionType", None
        if a.get("representation") in ("DATA_SET", "TABLE"):
            return "MTStringEventType", "String"
        if a["category"] == "SAMPLE":
            if token == "PATH_POSITION" or a.get("units", "").endswith("_3D"):
                return "MTThreeSpaceSampleType", "ThreeSpaceSampleDataType"
            return "MTSampleType", "Double"
        if token in ("ASSET_CHANGED", "ASSET_REMOVED", "ASSET_ADDED"):
            return "MTAssetEventType", "AssetEventDataType"
        if token == "MESSAGE":
            return "MTMessageType", "MessageDataType"
        group = self.classes.get(token, {}).get("group")
        if group == "controlled":
            return "MTControlledVocabEventType", "UInt32"
        if group == "numeric":
            integral = token in ("PART_COUNT", "LINE_NUMBER", "BLOCK_COUNT")
            return "MTNumericEventType", "Int32" if integral else "Double"
        return "MTStringEventType", "String"

    def declarations(self, definition):
        ids = self.types.get(definition, self.types["MTComponentType"])["declarations"]
        return {self.nodes[i]["name"]: self.nodes[i] for i in ids}

    def keys(self, node, observation=None):
        keys = []
        for name in (node.definition, node.datatype):
            if name in self.types:
                keys.append(f"i={self.types[name]['id']}")
        if node.kind == "item":
            attrs = node.source.attrib
            cls = self.classes.get(attrs["type"], {})
            sub = self.subclasses.get(attrs.get("subType"), {})
            # CLOCK_TIME is a native text EVENT, though Table 92 places
            # its class under samples. Verify the reference without claiming a sample.
            value_class = (
                cls
                if cls.get("group") != "sample" or attrs["category"] == "SAMPLE"
                else None
            )
            keys += [f"i={entry['id']}" for entry in (value_class, sub) if entry]
            if attrs.get("units") in self.units and (
                attrs["category"] == "SAMPLE" or attrs["units"] == "COUNT"
            ):
                keys.append(f"unit:{attrs['units']}")
            if (
                "enum" in cls
                and observation is not None
                and observation.text in self.fields(cls["enum"])
            ):
                keys.append(f"i={cls['enum']}:{observation.text}")
        return keys


@dataclass
class Instance:
    agent: str
    device: str
    kind: str
    subject: str
    path: str
    label: str
    definition: str
    source: ET.Element | None = None
    datatype: str | None = None
    vendor: str = ""
    declaration: int | None = None
    links: dict = field(default_factory=lambda: defaultdict(set))

    def link(self, relationship, child):
        self.links[relationship].add(child.path)

    def prop(self, name):
        return self.path + "/property/" + name

    @property
    def value_path(self):
        return self.prop("State") if self.definition == "MTConditionType" else self.path


@dataclass
class AssetInstance(Instance):
    timestamp: datetime | None = None
    expected: object = None
    status: str = "Good"
    unchecked: set = field(default_factory=set)


ASSET_TYPES = {
    "CuttingTool",
    "CuttingToolArchetype",
    "File",
    "FileArchetype",
    "RawMaterial",
    "QIFDocumentWrapper",
    "ComponentConfigurationParameters",
    "Pallet",
    "Fixture",
    "Part",
    "PartArchetype",
    "Process",
    "ProcessArchetype",
    "Task",
    "TaskArchetype",
}
ASSET_ATTRIBUTES = {
    "DeviceUuid": "String",
    "Hash": "String",
    "Name": "String",
    "ToolId": "String",
    "SerialNumber": "String",
    "Type": "String",
    "Code": "String",
    "Minimum": "Double",
    "Maximum": "Double",
    "NativeUnits": "String",
    "SignificantDigits": "Int32",
    "Units": "String",
    "CountDirection": "String",
    "Indices": "String",
    "Initial": "Double",
    "Limit": "Double",
    "Warning": "Double",
    "Nominal": "Double",
    "Count": "UInt32",
    "PositiveOverlap": "Int32",
    "NegativeOverlap": "Int32",
}
ASSET_SCOPES = {
    "MTCuttingToolType": {"toolId"},
    "MTCuttingToolArchetypeType": {"toolId"},
    "MTRawMaterialType": {"name"},
    "MTFileType": {"name"},
    "MTFileArchetypeType": {"name"},
    "MTToolLocationType": {"type", "positiveOverlap", "negativeOverlap"},
    "MTCuttingItemType": {"indices"},
    "MTCuttingItemsType": {"count"},
    "MTToolLifeType": {
        "countDirection",
        "type",
        "initial",
        "limit",
        "warning",
        "units",
    },
    "MTMeasurementType": {
        "code",
        "nominal",
        "minimum",
        "maximum",
        "units",
        "nativeUnits",
        "significantDigits",
    },
}


def asset_attributes(node):
    names = ASSET_SCOPES.get(node.definition, set())
    if node.kind == "asset":
        names = names | {"deviceUuid", "hash", "serialNumber"}
    return names


def asset_fields(parent, put):
    """Compare the inventory subset exercised by the mill, cppagent and recorded tools."""
    occurrences = Counter()
    if (parent.source.text or "").strip() or any(
        (e.tail or "").strip() for e in parent.source
    ):
        parent.unchecked.add("#text")
    for element in parent.source:
        name = local(element)
        key = None
        value = (element.text or "") + "".join(child.tail or "" for child in element)
        definition = "BaseDataVariableType"
        datatype = "String"
        status = "Good"
        if uri(element) != uri(parent.source) or parent.definition == "MTAssetType":
            parent.unchecked.add(element.tag)
            continue
        if name in (
            "CuttingToolLifeCycle",
            "CuttingItems",
            "CuttingItem",
            "Measurements",
        ):
            definition, datatype = f"MT{name}Type", None
            if name == "CuttingToolLifeCycle":
                name = "LifeCycle"
            elif name == "CuttingItem":
                key = element.get("indices")
            elif name == "Measurements" and parent.definition in (
                "MTFixtureType",
                "MTPalletType",
            ):
                definition = "MTPhysicalMeasurementsType"
        elif name == "CutterStatus":
            value = [
                (s.text or "").strip()
                for s in element.findall("Status", {"": uri(element)})
            ]
        elif name == "Location":
            definition = "MTToolLocationType"
        elif name == "CuttingToolArchetypeReference":
            definition = "MTCuttingToolArchetypeReferenceType"
        elif name in ("ToolLife", "CuttingToolLife", "ItemLife"):
            key = element.get("type")
            definition, datatype = "MTToolLifeType", "Double"
        elif parent.definition == "MTMeasurementsType" and name in (
            "CuttingDiameter",
            "FunctionalLength",
        ):
            key = element.get("code")
            definition, datatype = "MTMeasurementType", "Double"
        elif name not in (
            "Description",
            "ProgramToolNumber",
            "ProgramToolGroup",
            "Form",
        ):
            parent.unchecked.add(name)
            continue
        if datatype == "Double":
            try:
                value = float(value)
                if not math.isfinite(value):
                    raise ValueError
            except ValueError:
                status = (
                    "BadDecodingError" if (element.text or "").strip() else "BadNoData"
                )
                value = None
        path = parent.path + "/" + name
        if key and key.strip():
            path += "/" + segment(key)
            name += f"[{key}]"
        occurrences[path] += 1
        if (ordinal := occurrences[path]) > 1:
            path += f"/#{ordinal}"
            name += f"[#{ordinal}]"
        child = put(
            AssetInstance(
                parent.agent,
                parent.device,
                "asset-field",
                parent.subject,
                path,
                name,
                definition,
                element,
                datatype,
                timestamp=parent.timestamp,
                expected=value,
                status=status,
            ),
            parent,
            "HasComponent",
        )
        if datatype is None:
            asset_fields(child, put)
        else:
            for nested in element:
                if not (
                    local(element) == "CutterStatus"
                    and local(nested) == "Status"
                    and uri(nested) == uri(element)
                    and not nested.attrib
                    and not len(nested)
                ):
                    child.unchecked.add(nested.tag)


def graph(agent, probe, assets, vocabulary):
    """Construct the expected instance graph, resolving references in a second pass."""
    result = {}
    base = f"agent/{segment(agent)}"
    ns = uri(probe)
    native = {"": ns}

    def put(node, parent=None, via="Organizes"):
        if node.path in result:
            raise ValueError(f"Duplicate native identity {node.path}")
        result[node.path] = node
        if parent:
            parent.link(via, node)
        return node

    folder = put(Instance(agent, "", "agent", agent, base, agent, "FolderType"))
    inventory = put(
        Instance(
            agent, "", "folder", "Assets", base + "/assets", "Assets", "FolderType"
        ),
        folder,
    )
    devices = {}

    def add_device(device):
        uuid = device.get("uuid") or device.attrib["id"]
        root = f"{base}/device/{segment(uuid)}"
        machine = put(
            Instance(
                agent,
                uuid,
                "device",
                device.attrib["id"],
                root,
                device.get("name", uuid),
                "MTDeviceType",
                device,
            ),
            folder,
        )
        devices[uuid] = machine
        identities = {machine.subject: machine}
        parents = {}
        compositions = {
            n.attrib["id"]: n.attrib["type"]
            for n in device.findall(".//Compositions/Composition", native)
        }

        def child(
            parent,
            kind,
            path,
            name,
            definition,
            source=None,
            datatype=None,
            via="Organizes",
        ):
            ident = source.get("id", name) if source is not None else name
            node = put(
                Instance(
                    agent, uuid, kind, ident, path, name, definition, source, datatype
                ),
                parent,
                via,
            )
            if parent.definition in vocabulary.types:
                member = vocabulary.declarations(parent.definition).get(name)
                if member and member.get("reference") == via:
                    node.declaration = member["id"]
            if kind in ("item", "component", "composition"):
                if ident in identities:
                    raise ValueError(f"Ambiguous XML id {ident} in {uuid}")
                identities[ident] = node
            return node

        def walk(component):
            source = component.source
            for tag, definition in (
                ("Description", "MTDescriptionType"),
                ("Configuration", "MTConfigurationType"),
            ):
                element = source.find(tag, native)
                if element is not None:
                    if element.find("SensorConfiguration", native) is not None:
                        definition = "MTSensorConfigurationType"
                    nested = child(
                        component,
                        tag.lower(),
                        component.path + "/" + tag,
                        tag,
                        definition,
                        element,
                        via="HasComponent",
                    )
                    channels = element.findall(
                        "SensorConfiguration/Channels/Channel", native
                    )
                    if channels:
                        container = child(
                            nested,
                            "folder",
                            nested.path + "/channels",
                            "Channels",
                            "FolderType",
                        )
                        for channel in channels:
                            number = channel.attrib["number"]
                            child(
                                container,
                                "channel",
                                container.path + "/" + segment(number),
                                f"Channel[{number}]",
                                "MTChannelType",
                                channel,
                            )

            items = source.findall("DataItems/DataItem", native)
            for item, name in labels(items, lambda x: item_name(x, compositions)):
                path = root + "/item/" + segment(item.attrib["id"])
                definition, datatype = vocabulary.shape(item)
                node = child(
                    component,
                    "item",
                    path,
                    name,
                    definition,
                    item,
                    datatype,
                    "HasComponent",
                )
                parents[node.path] = component
                if node.definition in ("MTMessageType", "MTConditionType"):
                    component.link("HasEventSource", node)
                constraints = item.find("Constraints", native)
                if constraints is not None:
                    child(
                        node,
                        "constraints",
                        path + "/Constraints",
                        "Constraints",
                        "MTConstraintType",
                        constraints,
                        via="HasComponent",
                    )

            parts = source.findall("Compositions/Composition", native)
            if parts:
                container = child(
                    component,
                    "folder",
                    component.path + "/compositions",
                    "Compositions",
                    "FolderType",
                )
                for part, name in labels(parts, lambda x: pascal(x.attrib["type"])):
                    child(
                        container,
                        "composition",
                        root + "/composition/" + segment(part.attrib["id"]),
                        name,
                        "MTCompositionType",
                        part,
                    )
            children = source.findall("Components/*", native)
            if children:
                container = child(
                    component,
                    "folder",
                    component.path + "/components",
                    "Components",
                    "FolderType",
                )
                for part, name in labels(children, local):
                    node = child(
                        container,
                        "component",
                        root + "/component/" + segment(part.attrib["id"]),
                        name,
                        local(part) + "Type",
                        part,
                    )
                    if uri(part) != ns:
                        node.vendor = uri(part)
                    component.link("HasNotifier", node)
                    walk(node)

        walk(machine)
        for node in identities.values():
            for reference in node.source.findall("References/*", native):
                target = identities.get(
                    reference.get("idRef") or reference.get("dataItemId")
                )
                if target and uri(reference) == ns:
                    node.link("HasMTReference", target)
            if node.kind != "item":
                continue
            composition = identities.get(node.source.get("compositionId"))
            if composition:
                node.link("HasMTComposition", composition)
            source = node.source.find("Source", native)
            measured = None
            if source is not None:
                for key in ("dataItemId", "componentId", "compositionId"):
                    target = identities.get(source.get(key))
                    if target:
                        node.link("HasMTSource", target)
                        if target.kind == "item":
                            measured = target
            if node.definition == "MTConditionType":
                (measured or parents[node.path]).link("HasCondition", node)
                if measured:
                    parents[measured.path].link("HasEventSource", measured)

    for device in probe.find("Devices", native):
        add_device(device)

    inventory_by_id = {}
    for asset in assets.findall("{*}Assets/*"):
        if asset.get("removed") in ("true", "1"):
            continue
        key = asset.attrib["assetId"]
        uuid = asset.get("deviceUuid", "")
        vendor = uri(asset) if uri(asset) != uri(assets) else ""
        definition = (
            f"MT{local(asset)}Type"
            if not vendor and local(asset) in ASSET_TYPES
            else "MTAssetType"
        )
        node = put(
            AssetInstance(
                agent,
                uuid,
                "asset",
                key,
                base + "/asset/" + segment(key),
                f"{local(asset)}[{key}]",
                definition,
                asset,
                vendor=vendor,
                timestamp=instant(asset.get("timestamp"))
                if "timestamp" in asset.attrib
                else None,
            ),
            inventory,
        )
        asset_fields(node, put)
        inventory_by_id[key] = node
        if uuid in devices:
            devices[uuid].link("HasMTReference", node)
    for node in inventory_by_id.values():
        if node.definition == "MTCuttingToolType":
            reference = node.source.find(
                "CuttingToolArchetypeReference", {"": uri(node.source)}
            )
            if reference is not None and not reference.get("source", "").strip():
                target = inventory_by_id.get((reference.text or "").strip())
                if target and target.definition == "MTCuttingToolArchetypeType":
                    node.link("HasMTReference", target)
    return result


def observations(current):
    groups = defaultdict(list)
    for stream in current.findall("{*}Streams/{*}DeviceStream"):
        for component in stream.findall("{*}ComponentStream"):
            for obs in component.findall("*/*[@dataItemId]"):
                groups[(stream.get("uuid"), obs.attrib["dataItemId"])].append(obs)
    return groups


def unavailable(obs):
    return (
        (obs.text or "").strip() == "UNAVAILABLE"
        or local(obs) == "Unavailable"
        or obs.get("isUnavailable") in ("1", "true")
    )


def entries(element):
    """Compare a full /current with a full projection, including TABLE row cells."""

    def collect(node):
        return sorted(
            (entry.attrib["key"], collect(entry) if len(entry) else (entry.text or ""))
            for entry in node
            if entry.get("removed") not in ("true", "1")
        )

    return collect(element)


def instant(time):
    # Native 1.4 calibration dates use xs:date, newer releases use xs:dateTime.
    if "T" not in time:
        time = time[:10] + "T00:00:00" + time[10:]
    stamp = datetime.fromisoformat(time)
    return stamp.astimezone(UTC) if stamp.tzinfo else stamp.replace(tzinfo=UTC)


def expected_value(node, obs, vocabulary, assets):
    """Return the expected current value, quality and relevant status info bits."""
    text = obs.text or ""
    if unavailable(obs):
        return None, "BadNotConnected", 0
    status = {
        "INVALID": "BadSensorFailure",
        "UNVERIFIABLE": "Uncertain",
        "QUESTIONABLE": "Uncertain",
    }.get(obs.get("quality"), "Good")
    flags = 0x4000 if obs.get("resetTriggered") else 0
    a = node.source.attrib
    if node.datatype is None:
        value = local(obs)
    elif a.get("representation") == "TIME_SERIES" and node.datatype == "Double":
        points = text.split()
        if int(obs.attrib["sampleCount"]) != len(points):
            raise ValueError("sampleCount does not match scalar point count")
        value = float(points[-1])
        if len(points) > 1:
            flags = 0  # Only the first point bears the reset.
    elif node.datatype == "Double":
        value = float(text)
    elif node.datatype == "Int32":
        value = int(text)
    elif node.datatype == "UInt32":
        enum = vocabulary.classes[a["type"]]["enum"]
        value = vocabulary.fields(enum).get(text)
        if value is None:
            status = "BadOutOfRange"
    elif node.datatype == "ThreeSpaceSampleDataType":
        points = list(map(float, text.split()))
        if len(points) > 3:
            raise ValueError("Three-space representation contains more than one triple")
        value = dict(zip("XYZ", points + [math.nan] * (3 - len(points)), strict=True))
    elif node.datatype == "AssetEventDataType":
        kind = obs.get("assetType") or assets.get(text, "")
        value = {"AssetId": text, "AssetType": kind}
        if not kind:
            status = "Uncertain"
    elif node.datatype == "MessageDataType":
        value = {"NativeCode": obs.get("nativeCode"), "Text": text}
    elif a.get("representation") in ("DATA_SET", "TABLE"):
        value = entries(obs)
    else:
        value = text
    return value, status, flags


def decode(body, datatype):
    """Decode the exact NodeSet field order using Part 6 binary primitives."""
    stream = BytesIO(body)

    def string():
        (size,) = struct.unpack("<i", stream.read(4))
        if size == -1:
            return None
        if size < 0 or size > len(body) - stream.tell():
            raise ValueError("Invalid UA String length")
        return stream.read(size).decode("utf-8")

    if datatype == "ThreeSpaceSampleDataType":
        return dict(zip("XYZ", struct.unpack("<ddd", body), strict=True))
    if datatype == "MessageDataType":
        (mask,) = struct.unpack("<I", stream.read(4))
        if mask not in (0, 1):
            raise ValueError("Unexpected optional field mask")
        value = {"NativeCode": string() if mask else None, "Text": string()}
    elif datatype == "AssetEventDataType":
        value = {"AssetId": string(), "AssetType": string()}
    else:
        raise ValueError(f"Unexpected encoding for {datatype}")
    if stream.read():
        raise ValueError("Trailing ExtensionObject bytes")
    return value


def engineering_units(unit, vocabulary, *, asset=False):
    meaning = vocabulary.units.get(unit) if unit != "COUNT" else None
    if asset:
        extra = {
            "MINUTE": ("MIN", "min", "minute"),
            "GRAM": ("GRM", "g", "gram"),
            "CUBIC_MILLIMETER": ("MMQ", "mm³", "cubic millimetre"),
        }
        if unit in extra:
            code, display, description = extra[unit]
            meaning = {
                "id": int.from_bytes(code.encode(), "big"),
                "display": display,
                "description": description,
            }
    return {
        "namespaceUri": CEFACT if meaning else INSTANCES,
        "unitId": meaning["id"] if meaning else -1,
        "displayName": meaning["display"] if meaning else unit,
        "description": meaning["description"] if meaning else unit,
    }


def metadata(node, vocabulary, obs=None):
    """§§9.1, 9.3. Return expected metadata *only* for present native fields."""
    element = node.source
    if element is None:
        return {}
    ns = {"": uri(element)}
    attrs = element.attrib
    properties = {}

    if isinstance(node, AssetInstance):
        if node.kind == "asset":
            properties.update(AssetId=node.subject, AssetType=local(element))
            if node.timestamp:
                properties["Timestamp"] = node.timestamp
        for key in sorted(asset_attributes(node).intersection(attrs)):
            name = key[0].upper() + key[1:]
            value = attrs[key]
            dtype = ASSET_ATTRIBUTES[name]
            convert = {"String": str, "Double": float, "Int32": int, "UInt32": int}[
                dtype
            ]
            try:
                converted = convert(value)
                if dtype != "String" and not math.isfinite(converted):
                    raise ValueError
                properties[name] = converted
            except (ValueError, OverflowError):
                properties[name] = None
        if node.definition in ("MTMeasurementType", "MTToolLifeType"):
            unit = attrs.get("units")
            if not unit or not unit.strip():
                unit = (
                    "MILLIMETER"
                    if node.definition == "MTMeasurementType"
                    else {"MINUTES": "MINUTE", "WEAR": "MILLIMETER"}.get(
                        attrs.get("type")
                    )
                )
            if unit:
                properties["EngineeringUnits"] = engineering_units(
                    unit, vocabulary, asset=True
                )
            low, high = properties.get("Minimum"), properties.get("Maximum")
            if low is not None and high is not None and low < high:
                properties["EURange"] = [low, high]
        return properties
    if node.kind == "description":
        if element.get("model"):
            properties["Model"] = element.get("model")
        if element.text and element.text.strip():
            properties["Data"] = element.text.strip()
    elif node.kind == "constraints":
        choices = [x.text for x in element.findall("Value", ns)]
        if choices:
            properties["Values"] = choices
    elif node.kind == "configuration":
        sensor = element.find("SensorConfiguration", ns)
        if sensor is not None:
            element, attrs = sensor, sensor.attrib
    elif node.kind == "device":
        properties.update(Uuid=node.device, Name=node.label)
        if "mtconnectVersion" in attrs:
            properties["MTConnectVersion"] = attrs["mtconnectVersion"]
    elif node.kind == "item":
        source = element.findtext("Source", namespaces=ns)
        if source and source.strip():
            properties["SourceData"] = source.strip()
        for entry in element.findall("Filters/Filter", ns):
            if entry.get("type") in ("MINIMUM_DELTA", "PERIOD"):
                properties[pascal(entry.attrib["type"]) + "Filter"] = float(entry.text)
        if obs is not None and not unavailable(obs):
            if "duration" in obs.attrib:
                properties["Duration"] = 1000 * float(obs.get("duration"))
            if "sampleRate" in obs.attrib:
                properties["SampleRate"] = float(obs.get("sampleRate"))
            if "resetTriggered" in obs.attrib:
                properties["ResetTriggeredReason"] = obs.get("resetTriggered")

    names = {
        "XmlId": "id",
        "MTTypeName": "type",
        "MTSubTypeName": "subType",
        "Iso841Class": "iso841Class",
    }
    for name, declaration in vocabulary.declarations(node.definition).items():
        if declaration.get("reference") != "HasProperty":
            continue
        key = names.get(name, name[0].lower() + name[1:])
        value = properties.get(name, attrs.get(key))
        if value is None:
            child = {
                "FirwareVersion": "FirmwareVersion",
                "MTDescription": "Description",
            }.get(name, name)
            value = element.findtext(child, namespaces=ns)
        if value is None:
            continue
        dt = declaration["dataType"]
        if dt.startswith("ns=1;"):
            # Modern tokens such as TABLE have no numeric companion representation.
            labels_by_name = vocabulary.fields(int(dt.split("i=")[1]))
            if value not in labels_by_name:
                properties["Raw" + name] = value
                continue
            value = labels_by_name[value]
        elif dt == "i=10":
            (value,) = struct.unpack("<f", struct.pack("<f", float(value)))
        elif dt in ("i=11", "i=290"):
            value = float(value)
        elif dt in ("i=4", "i=6"):
            value = int(value)
        elif dt == "i=294":
            value = instant(value)
        properties[name] = value

    if node.definition == "MTControlledVocabEventType":
        enum = vocabulary.classes[attrs["type"]]["enum"]
        fields = vocabulary.fields(enum)
        labels_by_number = {n: label for label, n in fields.items()}
        properties["EnumStrings"] = [
            labels_by_number.get(index) for index in range(max(labels_by_number) + 1)
        ]
        properties["EnumValues"] = sorted(labels_by_number.items())
        if obs is not None and not unavailable(obs):
            properties["ValueAsText"] = obs.text

    unit = attrs.get("units")
    if unit and node.kind == "item" and node.definition == "MTStringEventType":
        # The bridge retains raw units on modern events such as ROTATION.
        properties["Units"] = unit
    if (
        unit
        and unit != "COUNT"
        and node.definition in ("MTSampleType", "MTThreeSpaceSampleType")
    ):
        properties["EngineeringUnits"] = engineering_units(unit, vocabulary)
    if node.definition == "MTSampleType":
        limits = [
            element.findtext("Constraints/" + field, namespaces=ns)
            for field in ("Minimum", "Maximum")
        ]
        if all(bound is not None for bound in limits):
            properties["EURange"] = list(map(float, limits))
    return properties
