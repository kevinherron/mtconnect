# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Verify the running lab across the wire with an OPC UA stack independent of Milo."""

import argparse
import asyncio
from datetime import datetime
from pathlib import Path
from urllib.parse import quote_plus
from urllib.request import urlopen
from xml.etree import ElementTree as ET

from asyncua import Client, ua
from asyncua.common.subscription import DataChangeEvent, OpcEvent

from live_ports import AGENTS

WASHER = "agent/legacy/device/Wash-12"
ROBOT = "agent/dotnet/device/34496410-b157-4314-b589-be5b061594d0"


def read_xml(port, path):
    with urlopen(f"http://127.0.0.1:{port}/{path}", timeout=5) as response:
        return ET.fromstring(response.read(1024 * 1024))


async def verify_declarations(client, node):
    """Match every declared ID, category and native type, including Agent devices."""
    categories = {"EVENT": 0, "CONDITION": 1, "SAMPLE": 2}

    def segment(value):
        return quote_plus(value, safe="*").replace("+", "%20").replace("~", "%7E")

    for agent, port in AGENTS.items():
        probe = await asyncio.to_thread(read_xml, port, "probe")
        header = probe.find("{*}Header")
        version = probe.tag.split("}")[0].rsplit(":", 1)[-1]
        status = f"agent/{agent}/property"
        assert await node(f"{status}/SchemaVersion").read_value() == version
        assert await node(f"{status}/InstanceId").read_value() == int(
            header.get("instanceId")
        )
        assert await node(f"{status}/NextSequence").read_value() > 0
        assert await node(f"{status}/LastContact").read_value()

        expected = {}
        devices = probe.find("{*}Devices")
        for device in devices:
            base = f"agent/{agent}/device/{segment(device.attrib['uuid'])}"
            for item in device.findall(".//{*}DataItems/{*}DataItem"):
                path = f"{base}/item/{segment(item.attrib['id'])}/property"
                assert f"{path}/XmlId" not in expected
                expected[f"{path}/XmlId"] = item.attrib["id"]
                expected[f"{path}/Category"] = categories[item.attrib["category"]]
                expected[f"{path}/MTTypeName"] = item.attrib["type"]

        assert expected, f"{agent} returned no devices or data items"
        paths = list(expected)
        for start in range(0, len(paths), 100):
            batch = paths[start : start + 100]
            values = await client.read_values([node(path) for path in batch])
            for path, actual in zip(batch, values, strict=True):
                assert actual == expected[path], (path, expected[path], actual)
        noun = "device" if len(devices) == 1 else "devices"
        print(
            f"{agent}: matched {len(paths) // 3} data items across {len(devices)} {noun}"
        )


async def verify_assets(folder):
    async with asyncio.timeout(45):
        while not (children := await folder.get_children()):
            await asyncio.sleep(0.5)

    # An agent and its mirror may be one refresh apart. Compare the identity
    # and XML of an asset present in both, independently of inventory order.
    assets = await asyncio.to_thread(read_xml, AGENTS["cpp"], "assets")
    tools = {
        asset.get("assetId"): asset for asset in assets.findall(".//{*}CuttingTool")
    }
    for node in children:
        properties = {
            (await p.read_browse_name()).Name: p for p in await node.get_properties()
        }
        key = await properties["AssetId"].read_value()
        if key in tools:
            actual = ET.fromstring(await properties["Xml"].read_value())
            assert actual.tag == tools[key].tag
            for name in ("assetId", "deviceUuid", "toolId"):
                assert actual.get(name) == tools[key].get(name)
            print(f"Matched cutting tool {key} from {len(children)} UA assets")
            return
    raise AssertionError("No shared CuttingTool asset")


async def verify_samples(subscription, node, port, item):
    snapshot = await asyncio.to_thread(read_xml, port, "current")
    header = snapshot.find("{*}Header")
    # Include a few seconds of history to cover an initial monitored value that
    # was queued before the XML snapshot. A restart resets the sequence range.
    start = max(int(header.get("firstSequence")), int(header.get("nextSequence")) - 32)
    changes = []
    async with asyncio.timeout(15):
        async for change in subscription:
            if not isinstance(change, DataChangeEvent) or change.node != node:
                continue
            value = change.data.monitored_item.Value
            value.StatusCode.check()
            assert value.SourceTimestamp and value.ServerTimestamp
            changes.append((value.SourceTimestamp, change.value))
            if len(set(changes)) >= 4:
                break

    samples = await asyncio.to_thread(read_xml, port, f"sample?from={start}&count=128")
    # The first observation in a new legacy buffer can be the startup
    # UNAVAILABLE sentinel. Only successful numeric readings are compared here.
    source = {
        (datetime.fromisoformat(e.get("timestamp")), float(e.text))
        for e in samples.findall(f".//*[@dataItemId='{item}']")
        if e.text != "UNAVAILABLE" and e.get("isUnavailable") not in ("true", "1")
    }
    common = source.intersection(changes)
    assert len(common) >= 2, f"{item} timestamp/value mismatch: {source} vs {changes}"
    print(
        f"Matched {len(common)} {item} changes by exact source time and value, latest {max(common)}"
    )


async def verify_condition(subscription, condition, model):
    # Read the server's own reflected event type to construct the select clauses.
    # Amendment 1 Tables 12 and 79 define both the severity and MTSeverity.
    event_type = ua.NodeId(4326, model)
    assert await condition.read_type_definition() == ua.NodeId(2660, model)
    await subscription.subscribe_events(
        sourcenode=condition, evtypes=event_type, queuesize=32
    )
    levels = {500: (2, "Temperature rising"), 1000: (0, "Overtemperature"), 0: (1, "")}
    transitions = []
    async with asyncio.timeout(45):
        async for message in subscription:
            if not isinstance(message, OpcEvent):
                continue
            event = message.event
            assert event.SourceNode == condition.nodeid
            assert event.NodeId == ua.NodeId(
                f"{condition.nodeid.Identifier}/condition/P01",
                condition.nodeid.NamespaceIndex,
            )
            assert event.EventType == event_type
            assert event.DataItemId == "system" and event.MTTypeName == "SYSTEM"
            assert event.Time and event.EventId and event.Quality.is_good()
            assert event.ConditionClassId == ua.NodeId(2423, model)
            assert event.BranchId == ua.NodeId() and event.ClientUserId == "Wash"
            assert event.Retain == (event.Severity != 0)
            assert (event.MTSeverity, event.Message.Text or "") == levels[
                event.Severity
            ]
            if event.Retain:
                assert event.NativeCode == "P01" and event.Qualifier == 0
                assert event.ActiveState.Text == "Active"
            else:
                assert not event.NativeCode and event.ActiveState.Text == "Inactive"

            # The adapter repeats active observations. Wait for a complete
            # normal → warning → fault → normal cycle even when joining mid-cycle.
            if event.LastSeverity == event.Severity:
                continue
            if not transitions and event.Severity != 500:
                continue
            transitions.append(event)
            if len(transitions) == len(levels):
                break

    assert [(e.LastSeverity, e.Severity) for e in transitions] == [
        (0, 500),
        (500, 1000),
        (1000, 0),
    ]
    assert len({e.EventId for e in transitions}) == 3
    print("One P01 condition activation, severity change and clear verified")


async def compose(*args):
    process = await asyncio.create_subprocess_exec(
        "docker", "compose", "-f", str(Path(__file__).with_name("compose.yaml")), *args
    )
    if await process.wait() != 0:
        raise RuntimeError(f"docker compose {args} failed")


async def wait_quality(subscription, node, code):
    async with asyncio.timeout(30):
        async for change in subscription:
            if isinstance(change, DataChangeEvent) and change.node == node:
                status = change.data.monitored_item.Value.StatusCode
                if status.value == code:
                    print(
                        f"Subscription {subscription.subscription_id} {status.name} {change.value}"
                    )
                    return
    raise AssertionError(f"Missing {ua.StatusCode(code).name} transition")


async def verify_recovery(subscription, temperature, angle):
    await compose("stop", "--timeout", "2", "legacy")
    try:
        await wait_quality(subscription, temperature, ua.StatusCodes.BadNoCommunication)
        await wait_quality(subscription, angle, ua.StatusCodes.Good)
    finally:
        await compose("start", "legacy")
    await wait_quality(subscription, temperature, ua.StatusCodes.Good)
    await verify_samples(subscription, temperature, AGENTS["legacy"], "temp")


async def verify(endpoint, restart):
    client = Client(endpoint)
    client.session_timeout = 120_000
    async with client:
        model = await client.get_namespace_index(
            "http://opcfoundation.org/UA/MTConnect/v2/"
        )
        instances = await client.get_namespace_index("urn:mtconnect:instances")

        def node(path):
            return client.get_node(ua.NodeId(path, instances))

        root = node("devices")
        assert root in await client.nodes.objects.get_children()
        agents = await root.get_children()
        assert all(
            node("agent/" + name) in agents for name in ("legacy", "dotnet", "cpp")
        )
        async with asyncio.timeout(30):
            for name in ("legacy", "dotnet", "cpp"):
                while not await node(f"agent/{name}/property/Connected").read_value():
                    await asyncio.sleep(0.5)

        assert await node(WASHER).read_type_definition() == ua.NodeId(2015, model)
        temperature = node(f"{WASHER}/item/temp")
        angle = node(f"{ROBOT}/item/angle")
        condition = node(f"{WASHER}/item/system")
        for sample, klass, unit in ((temperature, 2325, "CEL"), (angle, 2275, "DD")):
            assert await sample.read_type_definition() == ua.NodeId(2429, model)
            assert await sample.read_data_type() == ua.NodeId(ua.ObjectIds.Double)
            classes = await sample.get_referenced_nodes(ua.NodeId(2680, model))
            assert [target.nodeid for target in classes] == [ua.NodeId(klass, model)]
            eu = await node(
                f"{sample.nodeid.Identifier}/property/EngineeringUnits"
            ).read_value()
            assert eu.UnitId == int.from_bytes(unit.encode(), "big")

        assert await node(f"{ROBOT}/item/avail").read_value() == 0
        print(
            "Device, sample, class references, engineering units and availability verified"
        )
        await verify_declarations(client, node)
        await verify_assets(node("agent/cpp/assets"))

        # Client.__aexit__ stops the Publish loop before CloseSession deletes
        # subscriptions. Deleting the last subscription first races Publish.
        subscription = await client.create_subscription(100)
        for sample in (angle, temperature):
            await subscription.subscribe_data_change(sample, queuesize=16)
        await verify_samples(subscription, angle, AGENTS["dotnet"], "angle")
        await verify_samples(subscription, temperature, AGENTS["legacy"], "temp")
        await verify_condition(subscription, condition, model)
        if restart:
            await verify_recovery(subscription, temperature, angle)
    print("Interop checks passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", default="opc.tcp://127.0.0.1:4840/mtconnect")
    parser.add_argument(
        "--restart", action="store_true", help="stop and restart the legacy agent"
    )
    args = parser.parse_args()
    asyncio.run(verify(args.endpoint, args.restart))
