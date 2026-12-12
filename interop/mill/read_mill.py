# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Compare independent OPC UA reads with the controlled mill.

The expected type identifiers are literal NodeSet entries, independent of the Java
binding and code generator. Read the fixture's actual HTTP responses for data.
"""

import argparse
import asyncio
import json
from datetime import UTC, datetime
from pathlib import Path
from urllib.request import urlopen
from xml.etree import ElementTree as ET

from asyncua import Client, ua
from asyncua.common.structures104 import load_custom_struct

DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "target/mill.json"
MODEL = "http://opcfoundation.org/UA/MTConnect/v2/"
INSTANCE = "urn:mtconnect:instances"


def source(operation):
    with urlopen(f"http://127.0.0.1:15003/{operation}", timeout=5) as stream:
        return stream.read().decode("utf-8")


def utc(timestamp):
    return (
        timestamp.astimezone(UTC)
        .isoformat(timespec="milliseconds")
        .replace("+00:00", "Z")
    )


def display(value):
    if isinstance(value, float):
        return str(int(value)) if value.is_integer() else str(value)
    if isinstance(value, bool):
        return str(value).lower()
    return str(value)


class Audit:
    def __init__(self, client, namespaces):
        self.client = client
        self.model = namespaces.index(MODEL)
        self.instances = namespaces.index(INSTANCE)
        self.checks = {}
        self.references = {}

    def node(self, relative=""):
        return self.client.get_node(
            ua.NodeId("agent/fixture/device/mill-01" + relative, self.instances)
        )

    def check(self, group, name, expected, actual, note=""):
        self.checks.setdefault(group, []).append(
            {
                "name": name,
                "expected": display(expected),
                "actual": display(actual),
                "status": "pass" if expected == actual else "fail",
                "note": note,
            }
        )

    async def links(self, node, reference_id):
        if node.nodeid not in self.references:
            self.references[node.nodeid] = await node.get_references(
                direction=ua.BrowseDirection.Forward
            )
        return [
            ref
            for ref in self.references[node.nodeid]
            if ref.ReferenceTypeId == reference_id
        ]

    async def link(self, group, node, name, ref, target):
        links = await self.links(node, ref)
        # Compare identities, not just browse names. Check that exactly one matching edge exists.
        matches = [edge for edge in links if edge.NodeId == target]
        self.check(
            group,
            name,
            target.to_string(),
            matches[0].NodeId.to_string()
            if len(matches) == 1
            else " / ".join(edge.NodeId.to_string() for edge in links) or "Absent",
        )

    async def typed(self, group, node, browse_name, type_name, type_id):
        self.check(
            group, "BrowseName", browse_name, (await node.read_browse_name()).Name
        )
        ident = await node.read_type_definition()
        actual = await self.client.get_node(ident).read_browse_name()
        self.check(
            group,
            "HasTypeDefinition",
            f"{type_name} · ns={self.model};i={type_id}",
            f"{actual.Name} · {ident.to_string()}",
        )

    async def verify(self, xml):
        probe = ET.fromstring(xml["probe"])
        current = ET.fromstring(xml["current"])
        assets = ET.fromstring(xml["assets"])
        device = probe.find(".//{*}Device")
        items = {e.get("id"): e for e in device.iterfind(".//{*}DataItem")}
        readings = {
            e.get("dataItemId"): e for e in current.iter() if e.get("dataItemId")
        }
        tool = assets.find(".//{*}CuttingTool")

        def item(key):
            return self.node("/item/" + key)

        def model(i):
            return ua.NodeId(i, self.model)

        async def prop(group, node, key, expected):
            prop = self.client.get_node(
                ua.NodeId(node.nodeid.Identifier + "/property/" + key, self.instances)
            )
            self.check(group, key, expected, await prop.read_value())

        async def sample(key, group, value, datatype):
            node = item(key)
            dv = await node.read_data_value()
            self.check(group, "DataType", datatype, dv.Value.VariantType.name)
            self.check(group, "Value", value, dv.Value.Value)
            self.check(
                group,
                "SourceTimestamp",
                readings[key].get("timestamp"),
                utc(dv.SourceTimestamp),
            )
            self.check(group, "StatusCode", "Good", dv.StatusCode.name)

        root = self.node()
        await self.typed("device", root, device.get("name"), "MTDeviceType", 2015)
        for name, attribute in [
            ("XmlId", "id"),
            ("Name", "name"),
            ("Uuid", "uuid"),
            ("NativeName", "nativeName"),
        ]:
            await prop("device", root, name, device.get(attribute))
        await self.link(
            "device",
            self.client.nodes.server,
            "Server → HasNotifier",
            ua.NodeId(ua.ObjectIds.HasNotifier),
            root.nodeid,
        )
        await self.link(
            "device",
            root,
            "Organizes",
            ua.NodeId(ua.ObjectIds.Organizes),
            self.node("/components").nodeid,
        )

        axis = self.node("/component/x")
        temp = item("temp")
        await self.typed("axis", axis, "Linear[X]", "LinearType", 2110)
        await self.link(
            "axis",
            self.node("/component/axes"),
            "Axes → HasMTReference",
            model(2672),
            axis.nodeid,
        )
        await self.link(
            "axis",
            axis,
            "HasComponent",
            ua.NodeId(ua.ObjectIds.HasComponent),
            item("xpos").nodeid,
        )
        await self.typed(
            "position", item("xpos"), "ActualPosition", "MTSampleType", 2429
        )
        await self.link(
            "position", item("xpos"), "HasMTClassType", model(2680), model(2309)
        )
        await self.link(
            "position", item("xpos"), "HasMTSubClassType", model(2683), model(2480)
        )
        await sample("xpos", "position", float(readings["xpos"].text), "Double")

        await self.typed("temp", temp, "MotorTemperature", "MTSampleType", 2429)
        await self.link("temp", temp, "HasMTClassType", model(2680), model(2325))
        await sample("temp", "temp", float(readings["temp"].text), "Double")
        await prop("temp", temp, "XmlId", readings["temp"].get("dataItemId"))
        await prop("temp", temp, "MTTypeName", items["temp"].get("type"))
        await prop("temp", temp, "Category", 2)
        await prop(
            "temp",
            temp,
            "SignificantDigits",
            int(items["temp"].get("significantDigits")),
        )
        precision = [
            r.BrowseName.Name
            for r in await self.links(temp, ua.NodeId(ua.ObjectIds.HasProperty))
            if r.BrowseName.Name == "ValuePrecision"
        ]
        self.checks["precision"] = [
            {
                "name": "0:ValuePrecision",
                "expected": "Conversion described in §9.3.7.1",
                "actual": "Present" if precision else "Absent",
                "status": "skip",
                "note": "The standard gives no formula for converting significant digits to a fixed resolution. No numeric precision claim is made.",
            }
        ]

        await prop("units", temp, "Units", items["temp"].get("units"))
        eu_node = self.node("/item/temp/property/EngineeringUnits")
        eu = await eu_node.read_value()
        self.check(
            "units",
            "BrowseName namespace",
            0,
            (await eu_node.read_browse_name()).NamespaceIndex,
        )
        self.check(
            "units",
            "NamespaceUri",
            "http://www.opcfoundation.org/UA/units/un/cefact",
            eu.NamespaceUri,
        )
        self.check("units", "UnitId · CEL", 4408652, eu.UnitId)
        self.check(
            "units",
            "DisplayName",
            "°C",
            eu.DisplayName.Text,
            "The server uses the conventional symbol.",
        )
        bounds = await self.node("/item/temp/property/EURange").read_value()
        constraints = items["temp"].find("{*}Constraints")
        for key, actual in [("Minimum", bounds.Low), ("Maximum", bounds.High)]:
            self.check(
                "units",
                "EURange · " + key,
                float(constraints.findtext("{*}" + key)),
                actual,
            )
        await prop(
            "units",
            self.node("/item/temp/Constraints"),
            "Nominal",
            float(constraints.findtext("{*}Nominal")),
        )

        motor = self.node("/composition/motor")
        await self.typed("motor", motor, "Motor", "MTCompositionType", 2067)
        await prop("motor", motor, "XmlId", items["temp"].get("compositionId"))
        await self.link("motor", temp, "HasMTComposition", model(2687), motor.nodeid)
        await self.link("motor", temp, "HasMTSource", model(2689), motor.nodeid)
        await prop("motor", temp, "SourceData", items["temp"].findtext("{*}Source"))
        await self.link(
            "motor",
            self.node("/component/axes"),
            "Axes → HasMTReference",
            model(2672),
            temp.nodeid,
        )

        await self.typed(
            "vector", item("path"), "PathPosition", "MTThreeSpaceSampleType", 2641
        )
        vector = await item("path").read_value()
        self.check(
            "vector",
            "Structure type",
            "ThreeSpaceSampleDataType",
            type(vector).__name__,
        )
        for axis_name, coordinate in zip(
            "XYZ", readings["path"].text.split(), strict=True
        ):
            self.check(
                "vector", axis_name, float(coordinate), getattr(vector, axis_name)
            )
        await self.link(
            "vector", item("path"), "HasMTClassType", model(2680), model(2305)
        )
        self.check(
            "vector",
            "EngineeringUnits namespace",
            self.model,
            (
                await self.node(
                    "/item/path/property/EngineeringUnits"
                ).read_browse_name()
            ).NamespaceIndex,
        )
        self.check(
            "vector",
            "EURange present",
            False,
            any(
                r.BrowseName.Name == "EURange"
                for r in await self.links(
                    item("path"), ua.NodeId(ua.ObjectIds.HasProperty)
                )
            ),
        )

        for key, name, class_id in [
            ("availability", "Availability", 2149),
            ("execution", "Execution", 2170),
        ]:
            await self.typed(key, item(key), name, "MTControlledVocabEventType", 2626)
            await self.link(
                key, item(key), "HasMTClassType", model(2680), model(class_id)
            )
            await sample(key, key, 0, "UInt32")
            await prop(key, item(key), "ValueAsText", readings[key].text)
            labels = await self.node(f"/item/{key}/property/EnumStrings").read_value()
            self.check(key, "EnumStrings[0]", readings[key].text, labels[0].Text)

        await self.typed(
            "count", item("count"), "PartCount", "MTNumericEventType", 2438
        )
        await sample("count", "count", int(readings["count"].text), "Int32")
        await prop("count", item("count"), "ResetTrigger", 7)
        await self.typed("message", item("message"), "Message", "MTMessageType", 2471)
        message = await item("message").read_value()
        self.check(
            "message", "Structure type", "MessageDataType", type(message).__name__
        )
        self.check("message", "Text", readings["message"].text, message.Text)
        self.check(
            "message",
            "NativeCode",
            readings["message"].get("nativeCode"),
            message.NativeCode,
        )

        await self.typed(
            "asset", item("tool"), "AssetChanged", "MTAssetEventType", 2621
        )
        changed = await item("tool").read_value()
        self.check(
            "asset", "Structure type", "AssetEventDataType", type(changed).__name__
        )
        self.check("asset", "AssetId", readings["tool"].text, changed.AssetId)
        self.check(
            "asset", "AssetType", readings["tool"].get("assetType"), changed.AssetType
        )
        document = await self.client.get_node(
            ua.NodeId("agent/fixture/asset/EM-12/property/Xml", self.instances)
        ).read_value()
        actual_tool = ET.fromstring(document)
        for key in ("assetId", "deviceUuid", "toolId", "serialNumber"):
            self.check("inventory", key, tool.get(key), actual_tool.get(key))

        await self.typed(
            "system", item("system"), "SystemCondition", "MTConditionType", 2660
        )
        await self.link(
            "system", item("system"), "HasMTSource", model(2689), temp.nodeid
        )
        await self.link(
            "system",
            temp,
            "HasCondition",
            ua.NodeId(ua.ObjectIds.HasCondition),
            item("system").nodeid,
        )
        await self.link(
            "system",
            axis,
            "HasEventSource",
            ua.NodeId(ua.ObjectIds.HasEventSource),
            temp.nodeid,
        )
        await self.typed(
            "series",
            item("series"),
            "AverageTemperatureTimeSeries",
            "MTSampleType",
            2429,
        )
        await sample(
            "series", "series", float(readings["series"].text.split()[-1]), "Double"
        )
        await prop(
            "series",
            item("series"),
            "Duration",
            float(readings["series"].get("duration")) * 1000,
        )
        await prop(
            "series",
            item("series"),
            "SampleRate",
            float(items["series"].get("sampleRate")),
        )
        await self.link(
            "series", item("series"), "HasMTSource", model(2689), temp.nodeid
        )

        reference = self.client.get_node(model(2672))
        self.check(
            "reference",
            "ReferenceType",
            "HasMTReference",
            (await reference.read_browse_name()).Name,
        )
        self.check(
            "reference",
            "Symmetric",
            True,
            (await reference.read_attribute(ua.AttributeIds.Symmetric)).Value.Value,
        )
        self.check(
            "reference",
            "IsAbstract",
            False,
            (await reference.read_attribute(ua.AttributeIds.IsAbstract)).Value.Value,
        )
        await self.link(
            "reference",
            self.client.get_node(ua.NodeId(ua.ObjectIds.NonHierarchicalReferences)),
            "NonHierarchicalReferences → HasSubtype",
            ua.NodeId(ua.ObjectIds.HasSubtype),
            reference.nodeid,
        )
        mazak = self.client.get_node(
            ua.NodeId("agent/cpp/device/Mazak", self.instances)
        )
        mazak_tools = [
            edge
            for edge in await self.links(mazak, model(2672))
            if edge.BrowseName.Name.startswith("CuttingTool[")
        ]
        if not mazak_tools:
            raise RuntimeError(
                "Wait for Mazak cutting tools to populate before capturing evidence"
            )
        devices = await self.client.read_values(
            [
                self.client.get_node(
                    ua.NodeId(
                        edge.NodeId.Identifier + "/property/DeviceUuid", self.instances
                    )
                )
                for edge in mazak_tools
            ]
        )
        self.check(
            "reference",
            "All linked tool UUIDs match Mazak",
            len(mazak_tools),
            devices.count("Mazak"),
            "This use of HasMTReference is a gateway extension.",
        )
        children = await mazak.get_children()
        self.check(
            "reference",
            "Linked tools also listed as children",
            0,
            sum(self.client.get_node(edge.NodeId) in children for edge in mazak_tools),
        )


async def capture(endpoint, output):
    xml = {operation: source(operation) for operation in ["probe", "current", "assets"]}
    if json.loads(source("state"))["state"] != "ready":
        raise RuntimeError("Set the mill to ready before starting this check")
    async with Client(endpoint) as client:
        # Ask the server for its structured type definitions, independent of the Java model.
        audit = Audit(client, await client.get_namespace_array())
        for identifier in (2618, 2653, 2637):
            await load_custom_struct(
                client.get_node(ua.NodeId(identifier, audit.model))
            )
        await audit.verify(xml)
    data = {
        "capturedAt": utc(datetime.now(UTC)),
        "xml": xml,
        "groups": audit.checks,
        "modelIndex": audit.model,
        "instanceIndex": audit.instances,
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(
        json.dumps(data, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    results = [c for checks in audit.checks.values() for c in checks]
    print(
        {
            state: sum(c["status"] == state for c in results)
            for state in ("pass", "fail", "skip")
        }
    )
    failures = [check for check in results if check["status"] == "fail"]
    if failures:
        raise SystemExit(failures)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", default="opc.tcp://127.0.0.1:14840/mtconnect")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    asyncio.run(capture(**vars(parser.parse_args())))
