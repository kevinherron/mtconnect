"""Controlled observations and invalid declarations that cppagent may normalize."""

import asyncio
from xml.etree import ElementTree as ET

from asyncua import ua
from asyncua.common.subscription import DataChangeEvent

import catalog
from expectations import Vocabulary, decode, graph
from verify import Checks
from wire import Wire, render


def add_declarations(device):
    items = device.find("DataItems")
    # Older adapters can report a distinct, legacy Version alongside the
    # MTConnect document version. cppagent rejects the old attribute.
    device.set("version", "1.4")
    device.set("mtconnectVersion", "2.0")
    device.find("Components/Axes").set("sampleRate", "25")

    # Capture the adapter register and sampling parameters on the particular
    # type that declares them. The companion repeats many declarations.
    for key, name, register, hz in (
        ("message", "operator", "HMI_MESSAGE", None),
        ("tool", "toolLog", "TOOL_WRITE", None),
        ("path", "tip", "TOOL_CENTER_POINT", 50),
        ("count", "completed", "TOTAL_PARTS", 1),
        ("block", "command", "NC_BLOCK", 20),
        ("execution", "cycle", "NC_STATE", 10),
    ):
        signal = items.find(f"DataItem[@id='{key}']")
        signal.set("name", name)
        signal.set("representation", "VALUE")
        source = ET.Element("Source")
        source.text = register
        signal.insert(0, source)
        if hz:
            signal.set("sampleRate", str(hz))

    path = items.find("DataItem[@id='path']")
    path.attrib.update(
        significantDigits="6", coordinateSystem="MACHINE", nativeUnits="MILLIMETER_3D"
    )
    ET.SubElement(
        ET.SubElement(path, "Filters"), "Filter", type="PERIOD"
    ).text = "0.125"
    count = items.find("DataItem[@id='count']")
    count.attrib.update(significantDigits="6", nativeUnits="COUNT")
    bounds = ET.Element("Constraints")
    count.insert(1, bounds)
    for tag, value in (("Minimum", "0"), ("Maximum", "999999"), ("Nominal", "1000")):
        ET.SubElement(bounds, tag).text = value

    condition = device.find(".//DataItem[@id='system']")
    condition.attrib.update(representation="VALUE", sampleRate="10")

    # Native 2.0 Part 2 lists ORIENTATION as a SAMPLE and ROTATION as an
    # EVENT. Both can describe angles in three dimensions.
    ET.SubElement(
        items,
        "DataItem",
        id="head",
        category="SAMPLE",
        type="ORIENTATION",
        units="DEGREE_3D",
    )
    ET.SubElement(
        items,
        "DataItem",
        id="frame",
        category="EVENT",
        type="ROTATION",
        units="DEGREE_3D",
    )
    mode = ET.SubElement(
        items, "DataItem", category="EVENT", type="ROTARY_MODE", id="fixed-mode"
    )
    ET.SubElement(ET.SubElement(mode, "Constraints"), "Value").text = "SPINDLE"

    # Two deliberately ambiguous names. Only an ID can identify the correct source.
    for key in ("front", "rear"):
        ET.SubElement(
            items,
            "DataItem",
            category="SAMPLE",
            type="VOLTAGE",
            units="VOLT",
            id=key,
            name="supply",
        )
    ET.SubElement(items.find("DataItem[@id='front']"), "InitialValue").text = "0"
    for statistic, key, target in (
        ("MINIMUM", "floor", "front"),
        ("MAXIMUM", "ceiling", "supply"),
    ):
        item = ET.SubElement(
            items,
            "DataItem",
            category="SAMPLE",
            type="VOLTAGE",
            units="VOLT",
            id=key,
            statistic=statistic,
        )
        ET.SubElement(item, "Source", dataItemId=target).text = "supply"


async def initial_snapshot(audit):
    """Compare the controlled, partially populated /current before any action."""

    class ControlledChecks(Checks):
        def observation(self, node, sources, assets):
            # Some isolated negative controls intentionally have no initial
            # observation. Check those separately when their steps run.
            if sources or node.subject not in {
                "ceiling",
                "rear",
                "fixed-mode",
                "vector",
                "front",
                "jog",
                "floor",
            }:
                super().observation(node, sources, assets)

    def captured(operation):
        return ET.parse(audit.output / f"mill-{operation}.xml").getroot()

    vocabulary = Vocabulary(catalog.build())
    wire = Wire(audit.client, await audit.client.get_namespace_array(), vocabulary)
    nodes = graph("mill", captured("probe"), captured("assets"), vocabulary)
    checks = ControlledChecks(wire)
    await checks.instances(nodes, captured("current"), {}, wire.root(None))
    for row in checks.records:
        fixture = "mill-current.xml" if row.get("native") else "mill-probe.xml"
        if row["kind"] in ("asset", "asset-field"):
            fixture = "mill-assets.xml"
        row.update(
            scenario="controlled snapshot",
            fixture=fixture,
        )
        if row["status"] == "fail":
            print(
                f"{row['node']} {row['check']} expected {row['expected']!r}, got {row['actual']!r}"
            )
        audit.checks.append(row)


async def extra(audit):
    await initial_snapshot(audit)
    audit.step = "controlled edge cases"

    async def data(key):
        return await audit.item(key).read_data_value(raise_on_bad_status=False)

    async def publish(group, tag, key, value, **attrs):
        obs = audit.machine.push("mill", group, tag, key, value, **attrs)
        await audit.synced()
        return obs, await data(key)

    # §8.3.3 always retains a supplied name, even when the result is ambiguous.
    labels = {}
    for key in ("front", "rear"):
        node = audit.item(key)
        labels[key] = {
            "browse": render(await node.read_browse_name()),
            "display": render(await node.read_display_name()),
            "xmlId": await audit.item(key + "/property/XmlId").read_value(),
        }
    audit.check(
        "Duplicate sibling names",
        {
            key: {
                "browse": f"{audit.ns}:Voltage[supply]",
                "display": "Voltage[supply]",
                "xmlId": key,
            }
            for key in ("front", "rear")
        },
        labels,
        "front / rear",
        "policy",
        nodes=[audit.item(key).nodeid.to_string() for key in labels],
        note="Keep each supplied name in brackets. Resolve references by native ID.",
    )

    # Tables 189–190. No RotaryMode was observed in the initial snapshot.
    mode = await data("fixed-mode")
    audit.check(
        "Single constraint",
        ["UncertainSubstituteValue", 2, "SPINDLE"],
        [
            mode.StatusCode.name,
            mode.Value.Value,
            (await data("fixed-mode/property/ValueAsText")).Value.Value,
        ],
        "fixed-mode",
        "item",
        [2224, 2211],
        node=audit.item("fixed-mode").nodeid.to_string(),
    )

    obs, vector = await publish("Samples", "PathPosition", "path", "7 9")
    expected = {"X": 7.0, "Y": 9.0, "Z": "NaN"}
    value = vector.Value.Value
    actual = (
        render(decode(value.Body, "ThreeSpaceSampleDataType"))
        if isinstance(value, ua.ExtensionObject)
        else vector.StatusCode.name
    )
    audit.check(
        "Missing coordinate",
        expected,
        actual,
        "path",
        "item",
        [2305, 2641, 2637],
        obs,
        node=audit.item("path").nodeid.to_string(),
    )

    obs, malformed = await publish("Samples", "Orientation", "head", "0 1 2 3")
    audit.check(
        "Extra coordinate",
        "BadDecodingError",
        malformed.StatusCode.name,
        "head",
        "item",
        [2641, 2637],
        obs,
        node=audit.item("head").nodeid.to_string(),
    )

    for key, expected in (
        ("floor", [audit.item("front").nodeid.to_string()]),
        ("ceiling", []),
    ):
        edges = await audit.item(key).get_references(
            refs=ua.NodeId(2689, audit.model),
            direction=ua.BrowseDirection.Forward,
            includesubtypes=False,
        )
        audit.check(
            "Resolve source by ID",
            expected,
            [edge.NodeId.to_string() for edge in edges],
            key,
            "item",
            [2689],
            node=audit.item(key).nodeid.to_string(),
        )

    audit.step = "native quality and invalid values"
    for payload, attributes, status in (
        ("1", {"quality": "INVALID"}, "BadSensorFailure"),
        ("2", {"quality": "QUESTIONABLE"}, "Uncertain"),
        ("3", {"quality": "UNVERIFIABLE"}, "Uncertain"),
        ("not-a-voltage", {}, "BadDecodingError"),
        ("UNAVAILABLE", {}, "BadNotConnected"),
        ("-0.25", {}, "Good"),
    ):
        obs, value = await publish("Samples", "Voltage", "front", payload, **attributes)
        audit.check(
            "Native quality",
            status,
            value.StatusCode.name,
            "front",
            "item",
            [2341],
            obs,
            node=audit.item("front").nodeid.to_string(),
        )

    for label, status in (("FUTURE", "BadOutOfRange"), ("ACTIVE", "Good")):
        obs, value = await publish("Events", "Execution", "execution", label)
        text = await data("execution/property/ValueAsText")
        audit.check(
            "Enum fallback",
            [status, label],
            [value.StatusCode.name, text.Value.Value],
            "execution",
            "item",
            [2170, 2262],
            obs,
            node=audit.item("execution").nodeid.to_string(),
        )

    await asset_monitors(audit)


async def asset_monitors(audit):
    """A deleted inventory property must lose its previous Good value in both modes."""
    audit.step = "monitored asset removal"
    xml = audit.node("/asset/EM-12/property/Xml")

    async def wait_for_identity(key):
        prop = audit.node(f"/asset/{key}/property/AssetId")
        async with asyncio.timeout(15):
            while True:
                value = await prop.read_data_value(raise_on_bad_status=False)
                if value.StatusCode.is_good() and value.Value.Value == key:
                    return
                await asyncio.sleep(0.05)

    async def notification(subscription, expected, trace):
        async with asyncio.timeout(10):
            async for change in subscription:
                if not isinstance(change, DataChangeEvent):
                    continue
                status = change.data.monitored_item.Value.StatusCode.name
                asset_id = (
                    ET.fromstring(change.value).get("assetId") if change.value else None
                )
                trace.append([status, asset_id])
                if status == expected:
                    return trace[-1]
        raise RuntimeError("Subscription closed during inventory transition")

    await wait_for_identity("EM-12")
    monitors = {}
    for interval in (0, 250):
        sub = await audit.client.create_subscription(100)
        await sub.subscribe_data_change(xml, queuesize=16, sampling_interval=interval)
        trace = []
        initial = await notification(sub, "Good", trace)
        monitors[interval] = sub, trace, [initial]

    for key, expected in (("EM-99", "BadNodeIdUnknown"), ("EM-12", "Good")):
        with audit.machine.lock:
            audit.machine.asset = key
            audit.machine.push(
                "mill", "Events", "AssetChanged", "tool", key, assetType="CuttingTool"
            )
        await audit.synced()
        await wait_for_identity(key)
        read = await xml.read_data_value(raise_on_bad_status=False)
        audit.check(
            "Asset node read",
            expected,
            read.StatusCode.name,
            "EM-12",
            "asset",
            node=xml.nodeid.to_string(),
        )
        for sub, trace, states in monitors.values():
            states.append(await notification(sub, expected, trace))

    for interval, (sub, trace, states) in monitors.items():
        audit.check(
            "Monitored asset removal",
            [["Good", "EM-12"], ["BadNodeIdUnknown", None], ["Good", "EM-12"]],
            states,
            "EM-12",
            "subscription",
            node=xml.nodeid.to_string(),
            trace=trace,
            samplingInterval=interval,
            subscription=sub.subscription_id,
        )
        await sub.delete()
