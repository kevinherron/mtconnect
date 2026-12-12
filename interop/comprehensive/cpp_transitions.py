# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Disrupt the private behavior source while one UA session and monitored item stay open."""

import argparse
import asyncio
import json
import os
import subprocess
import time
from pathlib import Path
from xml.etree import ElementTree as ET

from asyncua import Client, ua
from asyncua.common.subscription import DataChangeEvent, OpcEvent

import catalog
import simulation
from expectations import Vocabulary, decode, entries, instant, local, observations
from verify import (
    DEFAULT_ENDPOINT,
    document_identity,
    download,
    fingerprint,
    provenance,
    results,
    save,
    synchronized,
)
from wire import Wire, render

HERE = Path(__file__).resolve().parent
DEVICE = "/device/mtc-behavior"
SOURCE = simulation.endpoints()["behavior"]


def docker(*args):
    return subprocess.check_output(
        ["docker", *args], cwd=HERE, text=True, timeout=45
    ).strip()


def own_container(project, service, port):
    """Use an immutable ID after matching the checkout, project, service and published port."""
    identity = docker("compose", "-p", project, "ps", "--quiet", service)
    if not identity:
        raise ValueError(f"No running {project} {service} container")
    (entry,) = json.loads(docker("inspect", identity))
    labels = entry["Config"]["Labels"]
    expected = {
        "project": project,
        "service": service,
        "project.working_dir": str(HERE),
        "project.config_files": str(HERE / "compose.yaml"),
    }
    for key, value in expected.items():
        if labels.get(f"com.docker.compose.{key}") != value:
            raise ValueError(
                f"{service} belongs to a different Compose deployment ({key})"
            )
    bindings = entry["HostConfig"]["PortBindings"]
    internal = "8000/tcp" if service == "adapter" else "5000/tcp"
    if bindings.get(internal) != [{"HostIp": "127.0.0.1", "HostPort": str(port)}]:
        raise ValueError(f"Unexpected {service} port binding")
    return entry["Id"]


async def fresh_current(url, stamps):
    """Require fresh native observations from this particular adapter command."""
    deadline = asyncio.get_running_loop().time() + 8
    while True:
        raw = await asyncio.to_thread(download, url, "current")
        doc = ET.fromstring(raw)
        emitted = {key: group[-1] for (_, key), group in observations(doc).items()}
        missing = [
            key
            for key, stamp in stamps.items()
            if key not in emitted
            or instant(emitted[key].get("timestamp")) != instant(stamp)
        ]
        if not missing:
            return raw, doc.find("{*}Header"), emitted
        if asyncio.get_running_loop().time() >= deadline:
            raise AssertionError(f"Missing fresh native observations: {missing}")
        await asyncio.sleep(0.05)


async def native(operation, ready=lambda _: True, timeout=15):
    body = b""
    deadline = time.monotonic() + timeout
    while True:
        try:
            body = await asyncio.to_thread(download, SOURCE, operation)
            if ready(ET.fromstring(body)):
                return body
        except OSError:
            if time.monotonic() > deadline:
                raise
        if time.monotonic() > deadline:
            raise TimeoutError(
                f"{operation} did not reflect the SHDR step: {body[:500]}"
            )
        await asyncio.sleep(0.05)


async def wait_value(node, expected):
    deadline = time.monotonic() + 20
    while True:
        value = await node.read_data_value(raise_on_bad_status=False)
        if value.StatusCode.is_good() and value.Value.Value == expected:
            return value.Value.Value
        if time.monotonic() > deadline:
            raise TimeoutError(f"{node} expected {expected!r}, got {value}")
        await asyncio.sleep(0.05)


class Transitions:
    def __init__(self, wire, output):
        self.w = wire
        self.output = output
        self.records = []
        self.scenario = "start"

    def node(self, suffix):
        return self.w.client.get_node(self.w.instance("agent/behavior" + suffix))

    def item(self, name):
        return self.node(f"{DEVICE}/item/{name}")

    def compare(
        self, node, check, expected, actual, kind="recovery", ids=(), **context
    ):
        expected, actual = render(expected), render(actual)
        agent = node.nodeid.Identifier.split("/")[1]
        self.records.append(
            dict(
                agent=agent,
                device=f"mtc-{agent}",
                scenario=self.scenario,
                kind=kind,
                node=node.nodeid.to_string(),
                subject=node.nodeid.Identifier.split("/")[-1],
                check=check,
                expected=expected,
                actual=actual,
                status="pass" if expected == actual else "fail",
                vocabulary=[f"i={n}" for n in ids],
                **context,
            )
        )

    async def read(self, operation, ready=lambda _: True):
        body = await native(operation, ready)
        (self.output / f"cpp-{self.scenario}-{operation}.xml").write_bytes(body)
        return ET.fromstring(body)

    async def current(self, ready):
        root = await self.read("current", ready)
        h = root.find("{*}Header")
        await synchronized(
            self.w, "behavior", int(h.get("instanceId")), int(h.get("nextSequence"))
        )
        return root

    async def watch(self, status, expected):
        trace = []
        try:
            async with asyncio.timeout(15):
                async for event in self.subscription:
                    if not isinstance(event, DataChangeEvent):
                        continue
                    dv = event.data.monitored_item.Value
                    trace.append(
                        [dv.StatusCode.name, event.value, render(dv.SourceTimestamp)]
                    )
                    if trace[-1][:2] == [status, expected]:
                        break
                else:
                    raise AssertionError("Voltage subscription closed during delivery")
        except TimeoutError as error:
            raise AssertionError(
                f"{self.scenario} expected voltage {[status, expected]}, got {trace}"
            ) from error
        self.compare(
            self.item("voltage"),
            "Retained monitored item",
            [status, expected],
            trace[-1][:2],
            "subscription",
            [2341],
            trace=trace,
            subscription=self.subscription.subscription_id,
        )

    async def start(self):
        current = ET.fromstring(await native("current")).find("{*}Header")
        await synchronized(
            self.w,
            "behavior",
            int(current.get("instanceId")),
            int(current.get("nextSequence")),
        )
        self.subscription = await self.w.client.create_subscription(50)
        await self.subscription.subscribe_data_change(
            self.item("voltage"), queuesize=128, sampling_interval=0
        )
        await asyncio.to_thread(simulation.step, "behavior", "reset")
        await self.watch("Good", 19.25)

    async def conditions(self):
        self.scenario = "activations"
        condition = self.item("hw")
        subscription = await self.w.client.create_subscription(50)
        await subscription.subscribe_events(
            condition,
            self.w.published(4326),
            queuesize=32,
            where_clause_generation=False,
        )
        previous = ET.fromstring(await native("current"))
        first = int(previous.find("{*}Header").get("nextSequence"))
        actions = [
            ("warning", "P01", 500, ["P01"]),
            ("fault", "F02", 1000, ["F02", "P01"]),
            ("escalate", "P01", 1000, ["F02", "P01"]),
            ("clear", "P01", 0, ["F02"]),
            ("normal", "F02", 0, []),
            ("unavailable", "C03", 0, None),
        ]
        try:
            for i, (step, key, severity, active) in enumerate(actions):
                stamp = await asyncio.to_thread(simulation.step, "behavior", step)
                sample = await native(
                    f"sample?from={first + i}&count=1",
                    lambda xml: xml.find(".//{*}Condition/*") is not None,
                )
                filename = f"cpp-{step}-sample.xml"
                (self.output / filename).write_bytes(sample)
                obs = ET.fromstring(sample).find(".//{*}Condition/*")
                async with asyncio.timeout(10):
                    async for notification in subscription:
                        if isinstance(notification, OpcEvent):
                            event = notification.event
                            break
                expected = {
                    "source": condition.nodeid,
                    "identity": self.item("hw/condition/" + key).nodeid,
                    "dataItemId": "voltage",
                    "eventType": self.w.published(4326),
                    "conditionClass": self.w.published(2419),
                    "time": instant(stamp),
                    "nativeCode": obs.get("nativeCode"),
                    "nativeSeverity": obs.get("nativeSeverity"),
                    "text": obs.text or "",
                    "severity": severity,
                    "retain": severity > 0,
                    "quality": "BadNotConnected" if active is None else "Good",
                }
                actual = {
                    "source": event.SourceNode,
                    "identity": event.NodeId,
                    "dataItemId": event.DataItemId,
                    "eventType": event.EventType,
                    "conditionClass": event.ConditionClassId,
                    "time": event.Time,
                    "nativeCode": event.NativeCode,
                    "nativeSeverity": event.NativeSeverity,
                    "text": event.Message.Text or "",
                    "severity": event.Severity,
                    "retain": event.Retain,
                    "quality": event.Quality.name,
                }
                self.compare(
                    condition,
                    "SHDR condition " + step,
                    expected,
                    actual,
                    "event",
                    [2419, 4326],
                    fixture=filename,
                    native=ET.tostring(obs, encoding="unicode"),
                    trace=dict(eventId=event.EventId.hex(), **render(actual)),
                )
                await synchronized(
                    self.w,
                    "behavior",
                    int(previous.find("{*}Header").get("instanceId")),
                    first + i + 1,
                )
                if active is not None:
                    codes = await self.item("hw/property/ActiveCodes").read_value()
                    self.compare(
                        condition,
                        "Active codes after " + step,
                        active,
                        sorted(codes),
                        "item",
                    )
        finally:
            await subscription.delete()
            await asyncio.to_thread(simulation.step, "behavior", "normal")

    async def readings(self):
        self.scenario = "sampling"
        previous = ET.fromstring(await native("current"))
        first = int(previous.find("{*}Header").get("nextSequence"))
        for action in ("bounds", "counter", "repeat", "repeat", "rate"):
            await asyncio.to_thread(simulation.step, "behavior", action)
        await self.current(
            lambda root: any(e.get("sampleRate") == "50" for e in root.iter())
        )
        filename = "cpp-sampling-sample.xml"
        data = await native(f"sample?from={first}")
        (self.output / filename).write_bytes(data)
        samples = ET.fromstring(data)
        for item, tag, expected in [
            ("voltage", "Voltage", ["-48", "0", "48"]),
            ("block", "BlockDiscrete", ["G01 X1", "G01 X1"]),
            ("current", "AmperageTimeSeries", ["3 3.1 3.2"]),
        ]:
            self.compare(
                self.item(item),
                "Reference agent repeat handling",
                expected,
                [e.text for e in samples.findall(".//{*}" + tag)],
                "native",
                fixture=filename,
                note="cppagent retains repeated DISCRETE blocks and suppresses duplicate identical series.",
            )
        for voltage in [-48, 0, 48]:
            await self.watch("Good", voltage)
        counter = await self.item("count").read_data_value()
        reset = await self.item("count/property/ResetTriggeredReason").read_value()
        self.compare(
            self.item("count"),
            "SHIFT reset",
            [0, True, 7],
            [counter.Value.Value, bool(counter.StatusCode.value & 0x4000), reset],
            "item",
            [2349],
            fixture=filename,
        )
        self.compare(
            self.item("current"),
            "Variable rate",
            [3.2, 50],
            [
                await self.item("current").read_value(),
                await self.item("current/property/SampleRate").read_value(),
            ],
            "item",
            [2273],
            fixture=filename,
        )

    async def patches(self):
        self.scenario = "data-set"
        address = simulation.endpoints()["modern"]
        for action in ("patch", "reset"):
            stamp = await asyncio.to_thread(simulation.step, "modern", action)
            keys = ("vars", "offsets")
            data, h, emitted = await fresh_current(address, dict.fromkeys(keys, stamp))
            filename = f"cpp-modern-{action}.xml"
            (self.output / filename).write_bytes(data)
            await synchronized(
                self.w, "modern", int(h.get("instanceId")), int(h.get("nextSequence"))
            )
            for key in keys:
                row = emitted[key]
                node = self.w.client.get_node(
                    self.w.instance(f"agent/modern/device/mtc-modern/item/{key}")
                )
                self.compare(
                    node,
                    "Projected entries after " + action,
                    entries(row),
                    entries(ET.fromstring(await node.read_value())),
                    "item",
                    fixture=filename,
                    native=ET.tostring(row, encoding="unicode"),
                )

    async def inventory(self, scenario, action, wanted, key):
        self.scenario = scenario
        prior = ET.fromstring(await native("current"))
        first = int(prior.find("{*}Header").get("nextSequence"))
        if action == "remove-material":
            await asyncio.to_thread(simulation.send, "behavior", "@REMOVE_ASSET@|RM-1")
        else:
            await asyncio.to_thread(simulation.step, "behavior", action)

        def matches(obs):
            return obs.text == key and int(obs.get("sequence", 0)) >= first

        current = await self.current(
            lambda xml: any(matches(obs) for obs in xml.iter())
        )
        event = next(obs for obs in current.iter() if matches(obs))
        assets = await self.read(
            "assets",
            lambda root: (
                {a.get("assetId") for a in root.findall("{*}Assets/*")} == set(wanted)
            ),
        )
        ident = self.item(event.get("dataItemId"))
        payload = await ident.read_value()
        type_name = local(event)
        ids = {"AssetChanged": [2405], "AssetRemoved": [2407], "AssetAdded": []}
        self.compare(
            ident,
            "AssetEventDataType",
            {"AssetId": key, "AssetType": event.get("assetType")},
            decode(payload.Body, "AssetEventDataType"),
            "item",
            ids[type_name],
            native=ET.tostring(event, encoding="unicode"),
            meaningful=True,
            fixture=f"cpp-{scenario}-current.xml",
        )

        await wait_value(self.node("/property/AssetCount"), len(wanted))
        device = self.node(DEVICE)
        folder = self.node("/assets")
        for asset in assets.findall("{*}Assets/*"):
            name = asset.get("assetId")
            node = self.node(f"/asset/{name}/property/Xml")
            # A modify keeps the count stable. Synchronize against the asset hash instead.
            await wait_value(
                self.node(f"/asset/{name}/property/Hash"), asset.get("hash")
            )
            actual = ET.fromstring(await node.read_value())
            self.compare(
                node,
                "Active asset XML",
                fingerprint(asset),
                fingerprint(actual),
                "asset",
                native=ET.tostring(asset, encoding="unicode"),
                fixture=f"cpp-{scenario}-assets.xml",
            )
            if name == "EM-12":
                self.compare(
                    node,
                    "Remaining tool life",
                    str(wanted[name]),
                    actual.findtext(".//{*}ToolLife"),
                    "asset",
                )

        targets = [self.node("/asset/" + i).nodeid for i in sorted(wanted)]
        await self.w.browse([device.nodeid, folder.nodeid, *targets])
        for node, reference in [(device, "HasMTReference"), (folder, "Organizes")]:
            links = self.w.targets(node.nodeid, reference)
            self.compare(
                node,
                reference,
                targets,
                sorted(links, key=render),
                "asset",
                [2672] if node == device else [],
            )
        for node in targets:
            self.compare(
                self.w.client.get_node(node),
                "Inverse HasMTReference",
                [device.nodeid],
                self.w.targets(node, "HasMTReference", False),
                "asset",
                [2672],
            )
        if key not in wanted:
            result = await self.node(f"/asset/{key}/property/Xml").read_data_value(
                raise_on_bad_status=False
            )
            self.compare(
                self.node("/assets"),
                "Removal invalidates the old NodeId",
                "BadNodeIdUnknown",
                result.StatusCode.name,
                "asset",
            )
        return assets

    async def tool_counter(self):
        """Find the monitored Variable by following qualified names from Assets."""
        w = self.w
        target = self.node("/assets").nodeid
        for reference, name in (
            ("Organizes", "CuttingTool[EM-12]"),
            ("HasComponent", "LifeCycle"),
            ("HasComponent", "ToolLife[MINUTES]"),
        ):
            await w.browse([target])
            (target,) = [
                ref.NodeId
                for ref in w.references(target, reference)
                if ref.BrowseName == ua.QualifiedName(name, w.ii)
            ]
        counter = w.client.get_node(target)
        self.compare(
            counter,
            "ToolLife identity",
            [
                self.node("/asset/EM-12/LifeCycle/ToolLife/MINUTES").nodeid,
                w.instance("type/MTToolLifeType"),
                w.type_id("Double"),
            ],
            [
                target,
                await counter.read_type_definition(),
                await counter.read_data_type(),
            ],
            "asset",
        )
        return counter

    async def tool_changes(self):
        assets = await self.inventory("add", "asset", {"EM-12": 86}, "EM-12")
        counter = await self.tool_counter()
        sub = await self.w.client.create_subscription(50)

        async def report(source):
            tool = source.find("{*}Assets/{*}CuttingTool[@assetId='EM-12']")
            expected = [counter.nodeid, "BadNodeIdUnknown", None]
            if tool is not None:
                life = tool.findtext(
                    "{*}CuttingToolLifeCycle/{*}ToolLife[@type='MINUTES']"
                )
                expected = [
                    counter.nodeid,
                    "Good",
                    float(life),
                    "Double",
                    instant(tool.attrib["timestamp"]),
                ]
            async with asyncio.timeout(10):
                async for change in sub:
                    if isinstance(change, DataChangeEvent):
                        value = change.data.monitored_item.Value
                        actual = [
                            change.node.nodeid,
                            value.StatusCode.name,
                            change.value,
                        ]
                        if tool is not None:
                            actual.extend(
                                [value.Value.VariantType.name, value.SourceTimestamp]
                            )
                        self.compare(
                            counter,
                            "Retained ToolLife notification",
                            expected,
                            actual,
                            "subscription",
                            subscription=sub.subscription_id,
                            monitoredItem=handle,
                            fixture=f"cpp-{self.scenario}-assets.xml",
                        )
                        return
            raise RuntimeError("Subscription closed during tool change")

        try:
            handle = await sub.subscribe_data_change(
                counter, queuesize=16, sampling_interval=0
            )
            await report(assets)
            await report(
                await self.inventory("modify", "modify", {"EM-12": 72}, "EM-12")
            )
            await report(await self.inventory("remove", "remove", {}, "EM-12"))
            removed = await counter.read_data_value(raise_on_bad_status=False)
            self.compare(
                counter,
                "Removed ToolLife read",
                "BadNodeIdUnknown",
                removed.StatusCode.name,
                "asset",
            )
            await report(await self.inventory("readd", "asset", {"EM-12": 86}, "EM-12"))
            self.compare(
                counter,
                "Re-added ToolLife identity",
                counter.nodeid,
                (await self.tool_counter()).nodeid,
                "asset",
            )
        finally:
            await sub.delete()

    async def replace(self, changed):
        self.scenario = "replace" if changed else "restore"
        before = (
            ET.fromstring(await native("probe"))
            .find("{*}Header")
            .get("deviceModelChangeTime")
        )
        await asyncio.to_thread(simulation.step, "behavior", self.scenario)
        probe = await self.read(
            "probe",
            lambda root: root.find("{*}Header").get("deviceModelChangeTime") != before,
        )
        after = probe.find("{*}Header").get("deviceModelChangeTime")
        self.compare(
            self.node(DEVICE),
            "Model change time advances",
            True,
            instant(after) > instant(before),
            trace=[before, after],
        )
        new, old, reading, digits, number = (
            ("gauged", "rpm", 10, 6, 2353)
            if changed
            else ("rpm", "gauged", 1500, 4, 2349)
        )
        stamp = await asyncio.to_thread(simulation.send, "behavior", f"{new}|{reading}")
        await self.current(
            lambda root: any(
                item.get("dataItemId") == new
                and instant(item.get("timestamp")) == instant(stamp)
                for item in root.iter()
            )
        )
        await wait_value(self.item("voltage/property/SignificantDigits"), digits)
        self.compare(
            self.item("voltage"),
            "Changed SignificantDigits",
            digits,
            await self.item("voltage/property/SignificantDigits").read_value(),
        )
        self.compare(
            self.item(new), "New reading", reading, await self.item(new).read_value()
        )
        self.compare(
            self.item(old),
            "Obsolete reading",
            "BadNodeIdUnknown",
            (
                await self.item(old).read_data_value(raise_on_bad_status=False)
            ).StatusCode.name,
        )
        ident = self.item("count").nodeid
        await self.w.browse([ident])
        self.compare(
            self.item("count"),
            "Replacement class",
            [self.w.published(number)],
            self.w.targets(ident, "HasMTClassType"),
            ids=[2680, number],
        )
        voltage = 23 if changed else 22
        await asyncio.to_thread(simulation.send, "behavior", f"voltage|{voltage}")
        await self.watch("Good", voltage)

    async def restart(self, identity):
        self.scenario = "restart"
        # Drain any earlier recovery notifications before observing the restart.
        await asyncio.to_thread(simulation.send, "behavior", "voltage|21")
        await self.watch("Good", 21)
        connected = self.node("/property/Connected")
        instance = self.node("/property/InstanceId")
        before = await instance.read_value()
        try:
            await asyncio.to_thread(docker, "stop", "-t", "2", identity)
            await wait_value(connected, False)
            await self.watch("BadNoCommunication", None)
            await self.healthy_peer()
            self.compare(
                connected, "Loss of communication", False, await connected.read_value()
            )
        finally:
            await asyncio.to_thread(docker, "start", identity)
        probe = await self.read(
            "probe", lambda p: int(p.find("{*}Header").get("instanceId")) != before
        )
        after = int(probe.find("{*}Header").get("instanceId"))
        await wait_value(instance, after)
        await wait_value(connected, True)
        self.compare(
            instance,
            "New instanceId",
            after,
            await instance.read_value(),
            trace=[before, after],
        )
        await self.watch("Good", 19.25)

    async def healthy_peer(self):
        """Prove the same item ID still advances on a different, live agent."""
        stamp = await asyncio.to_thread(simulation.send, "modern", "voltage|-4.25")
        try:
            body, h, emitted = await fresh_current(
                simulation.endpoints()["modern"], {"voltage": stamp}
            )
            filename = "cpp-peer-current.xml"
            (self.output / filename).write_bytes(body)
            obs = emitted["voltage"]
            await synchronized(
                self.w, "modern", int(h.get("instanceId")), int(h.get("nextSequence"))
            )
            voltage = self.w.client.get_node(
                self.w.instance("agent/modern/device/mtc-modern/item/voltage")
            )
            value = await voltage.read_data_value(raise_on_bad_status=False)
            self.compare(
                voltage,
                "Peer progress during outage",
                ["Good", float(obs.text), instant(obs.get("timestamp"))],
                [value.StatusCode.name, value.Value.Value, value.SourceTimestamp],
                fixture=filename,
            )
        finally:
            await asyncio.to_thread(simulation.step, "modern", "reset")

    async def overrun(self):
        self.scenario = "overrun"
        before = ET.fromstring(await native("current"))
        first = int(before.find("{*}Header").get("nextSequence"))
        await asyncio.to_thread(simulation.step, "behavior", "overrun")
        current = await self.current(
            lambda root: (
                int(root.find("{*}Header").get("firstSequence")) > first
                and root.findtext(".//{*}BlockCount") == "2999"
            )
        )
        h = current.find("{*}Header")
        self.compare(
            self.item("count"),
            "Original cursor fell out of buffer",
            True,
            first < int(h.get("firstSequence")),
            trace=[first, h.attrib],
        )
        self.compare(
            self.item("count"),
            "Latest observation after burst",
            2999,
            await self.item("count").read_value(),
        )
        # The native cursor alone cannot prove the UA follower actually lost
        # continuity. The existing voltage item must lose and recover quality.
        await self.watch("BadNoCommunication", None)
        await self.watch("Good", float(before.findtext(".//{*}Voltage")))


async def run(args):
    own_container(args.project, "adapter", simulation.CONTROL_PORT)
    identity = own_container(args.project, "behavior", SOURCE.rsplit(":", 1)[1])
    modern = simulation.endpoints()["modern"]
    own_container(args.project, "modern", modern.rsplit(":", 1)[1])
    # A repeated removal can be suppressed by cppagent even after re-adding
    # the same id. Start with an empty asset history on subsequent runs.
    initial = ET.fromstring(await native("current"))
    if any(
        item.get("dataItemId", "").startswith("machine_asset_")
        and item.text != "UNAVAILABLE"
        for item in initial.iter()
    ):
        previous = initial.find("{*}Header").get("instanceId")
        docker("restart", "-t", "2", identity)
        await native(
            "current",
            lambda root: (
                root.find("{*}Header").get("instanceId") != previous
                and root.findtext(".//{*}Voltage") == "19.25"
            ),
        )
    args.output.mkdir(parents=True, exist_ok=True)
    async with Client(args.endpoint) as client:
        model = catalog.build()
        w = Wire(client, await client.get_namespace_array(), Vocabulary(model))
        capture = provenance(client, model, "cpp-transitions", args.host)
        capture.update(namespaces=w.namespaces, complete=False)
        checks = Transitions(w, args.output)
        body = await native("probe")
        capture["agents"].append(
            document_identity(ET.fromstring(body), "behavior", body)
        )
        (args.output / "cpp-start-probe.xml").write_bytes(body)
        body = await asyncio.to_thread(download, modern, "probe")
        capture["agents"].append(document_identity(ET.fromstring(body), "modern", body))
        (args.output / "cpp-modern-probe.xml").write_bytes(body)
        started = time.monotonic()
        try:
            await checks.start()
            await checks.conditions()
            await checks.readings()
            await checks.patches()
            await checks.tool_changes()
            await checks.inventory(
                "material", "material", {"EM-12": 86, "RM-1": None}, "RM-1"
            )
            await checks.inventory(
                "clear-material", "remove-material", {"EM-12": 86}, "RM-1"
            )
            await checks.replace(True)
            await checks.replace(False)
            await checks.overrun()
            await checks.restart(identity)
            capture["complete"] = True
        except Exception as error:
            checks.compare(checks.node(""), "Scenario completed", True, repr(error))
            await asyncio.to_thread(simulation.step, "modern", "reset")
            await asyncio.to_thread(simulation.step, "behavior", "restore")
            await asyncio.to_thread(simulation.step, "behavior", "reset")
            raise
        finally:
            capture["elapsedSeconds"] = round(time.monotonic() - started, 3)
            save(args.output / "cpp-capture.json", capture)
            save(args.output / "cpp-checks.json", checks.records)
            if hasattr(checks, "subscription"):
                await checks.subscription.delete()
    results(checks.records)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument(
        "--project", default=os.getenv("COMPOSE_PROJECT_NAME", "mtverify-interop")
    )
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT)
    parser.add_argument("--host", default="standalone")
    asyncio.run(run(parser.parse_args()))
