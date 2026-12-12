# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Compare every lab probe declaration with a running UA server, without Milo.

Run uv run interop/audit_mapping.py --endpoint opc.tcp://HOST:PORT/mtconnect.
The default output is interop/target/inventory.json. Failed comparisons are written
to the inventory and cause a nonzero exit. No service is started or modified.
"""

import argparse
import asyncio
import json
import struct
from collections import Counter, defaultdict
from dataclasses import dataclass
from datetime import UTC, datetime
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from urllib.parse import quote_plus
from urllib.request import urlopen
from xml.etree import ElementTree as ET

from asyncua import Client, ua

ROOT = Path(__file__).resolve().parents[1]
NODESET = ROOT / "mtconnect-opc-ua/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml"
AGENTS = {"cpp": 15000, "dotnet": 15001, "legacy": 15002}
INSTANCES = "urn:mtconnect:instances"
CEFACT = "http://www.opcfoundation.org/UA/units/un/cefact"

# OPC 30070-1 Tables 10–11, common codes used by this lab.
UNITS = {
    "CELSIUS": "CEL",
    "DEGREE": "DD",
    "DEGREE/SECOND": "E96",
    "MILLIMETER": "MMT",
    "MILLIMETER_3D": "MMT",
    "MILLIMETER/SECOND": "C16",
    "PERCENT": "P1",
    "REVOLUTION/MINUTE": "RPM",
    "SECOND": "SEC",
}


def document(agent, path):
    with urlopen(f"http://127.0.0.1:{AGENTS[agent]}/{path}", timeout=10) as response:
        return ET.fromstring(response.read(8 * 1024 * 1024))


def local(element):
    return element.tag.split("}")[-1]


def segment(value):
    encoded = quote_plus(value, safe="*").replace("+", "%20").replace("~", "%7E")
    return encoded if len(encoded) <= 512 else "~" + sha256(value.encode()).hexdigest()


def pascal(text):
    return "".join(
        w if w == "PH" else w.capitalize() for w in text.split(":")[-1].split("_")
    )


def symbol(token, suffix="ClassType"):
    aliases = {"RESISTANCE": "Resistence", "WORKHOLDING_ID": "Workholding"}
    return aliases.get(token, pascal(token)) + suffix


class Companion:
    """Resolve the published IDs, supertypes and enum fields from the XML alone."""

    def __init__(self, root, index):
        types = {n.attrib["NodeId"]: n for n in root if local(n).endswith("Type")}
        self.ids = {}
        self.parents = {}
        self.categories = {}
        self.encodings = {}
        enum_fields = {}
        class_properties = {}
        for key, node in types.items():
            name = node.attrib["BrowseName"].removeprefix("1:")
            self.ids[name] = ua.NodeId(int(key.split("i=")[1]), index)
            fields = {
                field.get("Name"): int(field.get("Value"))
                for field in node.findall("{*}Definition/{*}Field[@Value]")
            }
            if name == "MTCategoryType":
                self.categories = fields
            for ref in node.findall("{*}References/{*}Reference"):
                if (
                    ref.get("ReferenceType") == "HasSubtype"
                    and ref.text in types
                    and ref.get("IsForward") == "false"
                ):
                    self.parents[name] = types[ref.text].get("BrowseName")[2:]
                if ref.get("ReferenceType") == "HasProperty":
                    if fields:
                        enum_fields[ref.text] = fields
                    elif local(node) == "UAObjectType":
                        class_properties[name] = ref.text
        # Class and DataType share a reference to the same EnumStrings property.
        self.enums = {
            name: enum_fields[prop]
            for name, prop in class_properties.items()
            if prop in enum_fields
        }

        for node in root.findall("{*}UAObject[@BrowseName='Default Binary']"):
            ref = node.find("{*}References/{*}Reference[@ReferenceType='HasEncoding']")
            self.encodings[types[ref.text].get("BrowseName")[2:]] = ua.NodeId(
                int(node.get("NodeId").split("i=")[1]), index
            )

    def shape(self, attributes):
        # §8.3.3, with explicit policies for newer representations and vectors.
        token = attributes["type"]
        category = attributes["category"]
        if category == "CONDITION":
            return "MTConditionType", None
        if attributes.get("representation") in ("DATA_SET", "TABLE"):
            return "MTStringEventType", "String"
        if category == "SAMPLE":
            if token == "PATH_POSITION" or attributes.get("units", "").endswith("_3D"):
                return "MTThreeSpaceSampleType", "ThreeSpaceSampleDataType"
            return "MTSampleType", "Double"
        if token in ("ASSET_CHANGED", "ASSET_REMOVED", "ASSET_ADDED"):
            return "MTAssetEventType", "AssetEventDataType"
        if token == "MESSAGE":
            return "MTMessageType", "MessageDataType"
        parent = self.parents.get(symbol(token)) if ":" not in token else None
        if parent == "MTControlledVocabEventClassType":
            return "MTControlledVocabEventType", "UInt32"
        if parent == "MTNumericEventClassType":
            integer = token in ("PART_COUNT", "LINE_NUMBER", "BLOCK_COUNT")
            return "MTNumericEventType", "Int32" if integer else "Double"
        return "MTStringEventType", "String"


@dataclass
class Declaration:
    record: dict
    attributes: dict
    lineage: tuple[tuple[str, str], ...]
    label: str
    definition: str
    datatype: str | None

    @property
    def path(self):
        return self.record["path"]

    @property
    def parent(self):
        return self.lineage[-1][0]

    @property
    def value_path(self):
        return self.path if self.datatype else self.path + "/property/State"

    def check(self, name, expected, actual, note="", *, skip=False, display=str):
        # Compare the complete source and UA values, even if only a digest will be shown.
        result = {
            "name": name,
            "expected": display(expected),
            "actual": display(actual),
            "status": "skip" if skip else "pass" if expected == actual else "fail",
        }
        if note:
            result["note"] = note
        self.record["checks"].append(result)


def declarations(agent, device, model):
    name, uuid = device.attrib["name"], device.attrib["uuid"]
    base = f"agent/{agent}/device/{segment(uuid)}"
    compositions = {
        c.attrib["id"]: c.attrib["type"] for c in device.findall(".//{*}Composition")
    }

    def label(item):
        representation = item.get("representation", "VALUE")
        return "".join(
            pascal(value)
            for value in (
                item.get("statistic", ""),
                compositions.get(item.get("compositionId"), ""),
                item.get("subType", ""),
                item.attrib["type"],
                representation if representation != "VALUE" else "",
                "CONDITION" if item.get("category") == "CONDITION" else "",
            )
        )

    def walk(component, lineage):
        items = component.findall("{*}DataItems/{*}DataItem")
        counts = Counter(map(label, items))
        for item in items:
            browse_name = label(item)
            if counts[browse_name] > 1:
                browse_name += "[" + item.get("name", item.attrib["id"]) + "]"
            record = {
                "agent": agent,
                "device": name,
                "uuid": uuid,
                "component": component.attrib["id"],
                "path": base + "/item/" + segment(item.attrib["id"]),
                "checks": [],
                **{
                    key: item.get(key, "")
                    for key in ("id", "type", "category", "units", "subType")
                },
            }
            yield Declaration(
                record, item.attrib, lineage, browse_name, *model.shape(item.attrib)
            )
        children = component.findall("{*}Components/*")
        counts = Counter(map(local, children))
        folder = lineage[-1][0] + "/components", "Components"
        for child in children:
            title = local(child)
            if counts[title] > 1 or title in ("Linear", "Rotary"):
                title += "[" + child.get("name", child.attrib["id"]) + "]"
            target = base + "/component/" + segment(child.attrib["id"])
            yield from walk(child, lineage + (folder, (target, title)))

    yield from walk(device, (("agent/" + agent, agent), (base, name)))


def batches(paths):
    paths = list(dict.fromkeys(paths))
    for i in range(0, len(paths), 64):
        yield paths[i : i + 64]


def raw(data):
    return data.Value.Value if data and data.Value else None


def addressed(ref):
    return f"{ref.BrowseName.Name} ({ref.NodeId.to_string()})"


class AddressSpace:
    def __init__(self, client, model, index):
        self.client = client
        self.model = model
        self.index = index
        self.links = {}
        self.extensions = {}

    def identifier(self, path):
        return ua.NodeId(path, self.index)

    def nodes(self, paths):
        return [self.client.get_node(self.identifier(p)) for p in paths]

    async def read(self, paths, attribute=ua.AttributeIds.Value):
        result = {}
        for batch in batches(paths):
            values = await self.client.read_attributes(self.nodes(batch), attribute)
            result.update(zip(batch, values, strict=True))
        return result

    async def browse(self, paths):
        for batch in batches(paths):
            for node, result in await self.client.browse_nodes(self.nodes(batch)):
                self.links[node.nodeid.Identifier] = result.References

    def references(self, path, kind):
        reference = self.model.ids.get(kind) or ua.NodeId(getattr(ua.ObjectIds, kind))
        return [r for r in self.links[path] if r.ReferenceTypeId == reference]

    def edge(self, path, kind, target):
        """Return the actual edge only when the relationship is unambiguous."""
        matches = [
            ref
            for ref in self.references(path, kind)
            if ref.NodeId == self.identifier(target)
        ]
        return matches[0] if len(matches) == 1 else None

    def check_hierarchy(self, item):
        parent = "devices"
        actual = []
        for target, _ in item.lineage:
            edge = self.edge(parent, "Organizes", target)
            actual.append(edge.BrowseName.Name if edge else "(missing)")
            parent = target
        item.check(
            "Hierarchy",
            " › ".join(name for _, name in item.lineage),
            " › ".join(actual),
            "Followed Organizes from MTConnectDevices through the component hierarchy.",
        )

        edge = self.edge(item.parent, "HasComponent", item.path)
        item.check("HasComponent", item.parent, item.parent if edge else "(missing)")
        item.check("BrowseName", item.label, edge.BrowseName.Name if edge else "")
        item.check(
            "NodeClass",
            "Variable" if item.datatype else "Object",
            edge.NodeClass.name if edge else "",
        )

    async def check_class(self, item, token, subtype=False):
        kind = "HasMTSubClassType" if subtype else "HasMTClassType"
        name = symbol(token, "SubClassType" if subtype else "ClassType")
        found = self.references(item.path, kind)
        actual = ", ".join(map(addressed, found))
        if ":" not in token and name in self.model.ids:
            item.check(kind, f"{name} ({self.model.ids[name].to_string()})", actual)
            return

        # Extension types have local IDs. Follow the inverse subtype reference
        # to check the derivation against the published base type.
        base = "MTDataItemSubClassType" if subtype else "MTDataItemClassType"
        if len(found) == 1:
            target = found[0]
            if target.NodeId not in self.extensions:
                parents = await self.client.get_node(target.NodeId).get_references(
                    ua.ObjectIds.HasSubtype,
                    ua.BrowseDirection.Inverse,
                    includesubtypes=False,
                )
                self.extensions[target.NodeId] = ", ".join(
                    p.NodeId.to_string() for p in parents
                )
            if (
                target.NodeId.NamespaceIndex == self.index
                and target.NodeClass == ua.NodeClass.ObjectType
            ):
                actual = f"{target.BrowseName.Name} ← {self.extensions[target.NodeId]}"
        item.check(
            kind,
            f"{name} ← {self.model.ids[base].to_string()}",
            actual,
            f"Local extension. Verified the subtype relationship to {base}.",
        )


async def check_metadata(space, items):
    model = space.model
    ancestors = [path for item in items for path, _ in item.lineage]
    await space.browse(["devices", *ancestors] + [item.path for item in items])
    properties = {
        item.path: {
            r.BrowseName.Name: r.NodeId
            for r in space.references(item.path, "HasProperty")
        }
        for item in items
    }
    wanted = {
        "XmlId",
        "Category",
        "MTTypeName",
        "MTSubTypeName",
        "Units",
        "EngineeringUnits",
        "EnumStrings",
    }
    data = await space.read(
        n.Identifier
        for mapping in properties.values()
        for key, n in mapping.items()
        if key in wanted and n.NamespaceIndex == space.index
    )
    variables = [item.path for item in items if item.datatype]
    datatypes = await space.read(variables, ua.AttributeIds.DataType)
    ranks = await space.read(variables, ua.AttributeIds.ValueRank)

    for item in items:
        attributes = item.attributes
        props = {
            name: raw(data[node.Identifier])
            for name, node in properties[item.path].items()
            if name in wanted
            and node.NamespaceIndex == space.index
            and data[node.Identifier].StatusCode.is_good()
        }
        item.check("XmlId", attributes["id"], props.get("XmlId"))
        item.check("MTTypeName", attributes["type"], props.get("MTTypeName"))
        item.check(
            "Category", model.categories[attributes["category"]], props.get("Category")
        )
        if "subType" in attributes:
            item.check(
                "MTSubTypeName", attributes["subType"], props.get("MTSubTypeName")
            )
        space.check_hierarchy(item)
        definitions = space.references(item.path, "HasTypeDefinition")
        item.check(
            "TypeDefinition",
            f"{item.definition} ({model.ids[item.definition].to_string()})",
            ", ".join(map(addressed, definitions)),
        )
        await space.check_class(item, attributes["type"])
        if "subType" in attributes:
            await space.check_class(item, attributes["subType"], True)
        if "compositionId" in attributes:
            path = (
                item.path.split("/item/")[0]
                + "/composition/"
                + segment(attributes["compositionId"])
            )
            item.check(
                "HasMTComposition",
                space.identifier(path).to_string(),
                ", ".join(
                    r.NodeId.to_string()
                    for r in space.references(item.path, "HasMTComposition")
                ),
            )

        if item.datatype:
            expected = model.ids.get(item.datatype) or ua.NodeId(
                getattr(ua.ObjectIds, item.datatype)
            )
            actual = raw(datatypes[item.path])
            item.check(
                "DataType",
                expected.to_string(),
                actual.to_string() if actual else "",
                item.datatype,
            )
            item.check("ValueRank", -1, raw(ranks[item.path]))
        else:
            events = space.references(item.parent, "HasEventSource")
            item.check(
                "HasEventSource",
                True,
                any(r.NodeId == space.identifier(item.path) for r in events),
            )
        if item.definition == "MTControlledVocabEventType":
            check_labels(item, model, props)
        if attributes["category"] == "SAMPLE":
            check_units(item, props)


def check_labels(item, model, props):
    enum = model.enums[symbol(item.attributes["type"])]
    labels = [""] * (max(enum.values()) + 1)
    for key, index in enum.items():
        labels[index] = key
    actual = props.get("EnumStrings")
    item.check(
        "EnumStrings",
        " | ".join(labels),
        " | ".join(v.Text or "" for v in actual) if isinstance(actual, list) else "",
    )


def check_units(item, props):
    unit = item.attributes.get("units")
    eu = props.get("EngineeringUnits")
    if not unit:
        item.check(
            "EngineeringUnits",
            "",
            getattr(eu, "UnitId", ""),
            "No units attribute in the native probe.",
            skip=True,
        )
        return
    item.check("Units", unit, props.get("Units"))
    code = UNITS.get(unit)
    standard = code is not None
    expected = (
        f"{CEFACT} {int.from_bytes(code.encode(), 'big')}"
        if standard
        else f"{INSTANCES} -1 {unit}"
    )
    actual = ""
    if isinstance(eu, ua.EUInformation):
        actual = f"{eu.NamespaceUri} {eu.UnitId}"
        if not standard:
            actual += f" {eu.DisplayName.Text}"
    item.check(
        "EngineeringUnits",
        expected,
        actual,
        f"UN/CEFACT {code}"
        if standard
        else "Outside Tables 10–11. Checked the local fallback.",
    )


def observations(root):
    for stream in root.findall("{*}Streams/{*}DeviceStream"):
        for element in stream.findall(".//*[@dataItemId]"):
            key = (stream.attrib["uuid"], element.attrib["dataItemId"])
            yield key, element


def instant(element):
    # asyncua exposes UTC datetimes at microsecond resolution, even for a
    # source timestamp with seven fractional digits (the .NET agent).
    return datetime.fromisoformat(element.attrib["timestamp"]).astimezone(UTC)


def entries(element):
    # The C++ agent can include a removal marker even in /current (e.g.
    # AssetCountDataSet at startup). An empty string is a distinct, live entry.
    return sorted(
        (entry.get("key"), entry.text or "")
        for entry in element
        if entry.get("removed") not in ("true", "1")
    )


def decoded(value, datatype, model):
    """Decode the lab's two UA binary structures without using generated Java codecs."""
    if not isinstance(value, ua.ExtensionObject):
        return value
    if value.TypeId != model.encodings.get(datatype):
        raise ValueError(f"Unexpected encoding {value.TypeId.to_string()}")
    if datatype == "ThreeSpaceSampleDataType":
        return struct.unpack("<ddd", value.Body)
    if datatype == "AssetEventDataType":
        body = BytesIO(value.Body)

        def string():
            (length,) = struct.unpack("<i", body.read(4))
            text = body.read(length)
            if length != len(text):
                raise ValueError("Invalid UA String length")
            return text.decode("utf-8")

        result = string(), string()
        if body.read():
            raise ValueError("Trailing asset event bytes")
        return result
    raise ValueError(f"Unsupported structure {datatype}")


def digest(value):
    payload = json.dumps(value, ensure_ascii=False).encode()
    return "SHA-256 " + sha256(payload).hexdigest()[:16]


def compare(item, value, observation, model, current):
    text = observation.text or ""
    datatype = item.datatype
    actual = raw(value)
    missing = (
        text.strip() == "UNAVAILABLE"
        or local(observation) == "Unavailable"
        or observation.get("isUnavailable") in ("1", "true")
    )
    quality = {"INVALID": "BadSensorFailure", "UNVERIFIABLE": "Uncertain"}.get(
        observation.get("quality"), "Good"
    )
    item.check(
        "StatusCode", "BadNotConnected" if missing else quality, value.StatusCode.name
    )
    note = ""
    hide = False
    if missing:
        expected = None
        note = "UNAVAILABLE maps to a null UA value."
        item.check(
            "Value",
            expected,
            actual,
            note,
            display=lambda v: "null" if v is None else "non-null",
        )
        return
    elif datatype is None:
        expected = local(observation)
        note = "Read the condition State property. Event delivery is tested separately."
    elif datatype == "Double":
        expected = float(text)
    elif datatype == "Int32":
        expected = int(text)
    elif datatype == "UInt32":
        expected = model.enums[symbol(item.record["type"])][text]
        note = f"{text} in the companion enumeration."
    elif datatype == "AssetEventDataType":
        expected = (text, observation.get("assetType"))
        actual = decoded(actual, datatype, model)
        note = "Decoded AssetId and AssetType from the binary ExtensionObject."
    elif datatype == "ThreeSpaceSampleDataType":
        expected = tuple(map(float, text.split()))
        actual = decoded(actual, datatype, model)
        note = "Decoded the three binary Double coordinates."
    elif item.attributes.get("representation") == "DATA_SET":
        if not current:
            item.check(
                "Value", "", "", "A sample delta cannot verify the full set.", skip=True
            )
            return
        expected = entries(observation)
        actual = entries(ET.fromstring(actual))
        hide = True
        note = "Compared all current keys and values, sorted by key."
    elif datatype == "String":
        expected = text
        hide = item.record["agent"] == "cpp"
    else:
        item.check(
            "Value", "", "", f"No independent decoder for {datatype}.", skip=True
        )
        return

    if hide:
        # Keep text from third-party recordings out of the audit output.
        item.check(
            "Value",
            expected,
            actual,
            (note + " Text shown as a fingerprint.").strip(),
            display=digest,
        )
    else:
        item.check("Value", expected, actual, note)


async def check_values(space, agent, items, instance_id):
    # The mirror can trail the agent by a polling interval. Match the UA time
    # against independent observations on both sides of the UA read.
    # This checks identity, value and source time. It does not measure latency.
    current = document(agent, "current")
    values = await space.read(i.value_path for i in items)
    header = current.find("{*}Header")
    start = max(int(header.get("firstSequence")), int(header.get("nextSequence")) - 512)
    sample = document(agent, f"sample?from={start}&count=1024")
    candidates = defaultdict(dict)
    for source, doc in (("sample", sample), ("current", current)):
        if doc.find("{*}Header").get("instanceId") != instance_id:
            raise RuntimeError(f"{agent} restarted during the audit")
        for key, observation in observations(doc):
            candidates[key][instant(observation)] = observation, source

    for item in items:
        value = values[item.value_path]
        key = (item.record["uuid"], item.record["id"])
        time = value.SourceTimestamp
        options = candidates[key]
        if time not in options:
            latest = max(options).isoformat() if options else "Missing observation"
            item.check(
                "SourceTimestamp",
                latest,
                time.isoformat() if time else "",
                "No time match in the current snapshot or bounded sample window.",
            )
            item.check(
                "Value", "", "", "Missing a time-aligned observation.", skip=True
            )
            continue
        observation, source = options[time]
        item.check(
            "SourceTimestamp",
            instant(observation).isoformat(),
            time.isoformat(),
            f"/{source} sequence {observation.get('sequence')}, UTC to microseconds.",
        )
        try:
            compare(item, value, observation, space.model, source == "current")
        except (TypeError, ValueError, KeyError, struct.error, ET.ParseError) as error:
            item.check("Value", item.datatype or "State", "Decode failed", str(error))


async def audit(endpoint):
    report = {
        "capturedAt": datetime.now(UTC).isoformat(timespec="seconds"),
        "agents": [],
        "items": [],
    }
    client = Client(endpoint)
    client.session_timeout = 120_000
    async with client:
        root = ET.parse(NODESET).getroot()
        uri = root.find("{*}NamespaceUris/{*}Uri").text
        model = Companion(root, await client.get_namespace_index(uri))
        space = AddressSpace(client, model, await client.get_namespace_index(INSTANCES))
        for agent in AGENTS:
            probe = document(agent, "probe")
            header = probe.find("{*}Header")
            instance_id = header.attrib["instanceId"]
            version = probe.tag.split("}")[0].rsplit(":", 1)[1]
            paths = [
                f"agent/{agent}/property/{key}"
                for key in ("Connected", "InstanceId", "SchemaVersion")
            ]
            if await client.read_values(space.nodes(paths)) != [
                True,
                int(instance_id),
                version,
            ]:
                raise RuntimeError(
                    f"UA server is not synchronized to {agent} instance {instance_id}"
                )
            devices = probe.find("{*}Devices")
            items = [
                item
                for device in devices
                for item in declarations(agent, device, model)
            ]
            if not items or len({i.path for i in items}) != len(
                probe.findall(".//{*}DataItems/{*}DataItem")
            ):
                raise RuntimeError(f"{agent} probe has duplicate or unvisited item IDs")
            await check_metadata(space, items)
            await check_values(space, agent, items, instance_id)
            report["agents"].append(
                {
                    "id": agent,
                    "schema": version,
                    "version": header.attrib["version"],
                    "devices": [d.attrib["name"] for d in devices],
                    "itemCount": len(items),
                }
            )
            report["items"].extend(i.record for i in items)
            totals = Counter(c["status"] for i in items for c in i.record["checks"])
            print(f"{agent} {version}: {len(items)} declarations · {dict(totals)}")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", default="opc.tcp://127.0.0.1:4840/mtconnect")
    parser.add_argument(
        "--output", type=Path, default=ROOT / "interop/target/inventory.json"
    )
    args = parser.parse_args()
    report = asyncio.run(audit(args.endpoint))
    contents = json.dumps(report, ensure_ascii=True, separators=(",", ":"))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(contents + "\n", encoding="utf-8")

    failures = 0
    for item in report["items"]:
        for check in item["checks"]:
            if check["status"] == "fail":
                failures += 1
                print(item["path"], check)
    if failures:
        raise SystemExit(f"{failures} failed comparisons")


if __name__ == "__main__":
    main()
