# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Wire regressions against a disposable server and two local HTTP sources."""

import argparse
import asyncio
import json
import time
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from importlib.metadata import version
from pathlib import Path
from urllib.request import urlopen
from xml.etree import ElementTree as ET

from asyncua import Client, ua
from asyncua.common.subscription import DataChangeEvent, OpcEvent

from controlled import source
from edge_cases import extra
from lab import JAR, gateway

MODEL = "http://opcfoundation.org/UA/MTConnect/v2/"
INSTANCE = "urn:mtconnect:instances"
DEVICE = "/device/mill-01"


def read(machine, operation):
    with urlopen(machine.url + "/" + operation, timeout=5) as response:
        return response.read().decode()


async def value(node):
    return await node.read_data_value(raise_on_bad_status=False)


async def wait(node, expected, *, status="Good", timeout=15):
    deadline = time.monotonic() + timeout
    while True:
        current = await value(node)
        if current.StatusCode.name == status and current.Value.Value == expected:
            return current
        if time.monotonic() >= deadline:
            raise TimeoutError(f"{node} expected {status} {expected!r}, got {current}")
        await asyncio.sleep(0.05)


async def take(sub, kind, count=1):
    result = []
    async with asyncio.timeout(12):
        async for msg in sub:
            if isinstance(msg, kind):
                result.append(msg.event if kind is OpcEvent else msg)
                if len(result) == count:
                    return result
    raise RuntimeError("Subscription closed early")


def iso(date):
    return date.isoformat(timespec="microseconds")


def fields(event):
    return {
        "type": event.EventType.to_string(),
        "source": event.SourceNode.to_string(),
        "eventId": event.EventId.hex(),
        "time": iso(event.Time),
        "received": iso(event.ReceiveTime),
        "text": event.Message.Text or "",
        "severity": event.Severity,
        "nativeCode": event.NativeCode,
    }


class Run:
    def __init__(self, client, machine, peer, output, *, condition_refresh=True):
        self.condition_refresh = condition_refresh
        self.client = client
        self.machine = machine
        self.peer = peer
        self.output = output
        self.checks = []
        self.step = "startup"

    def node(self, path, agent="mill"):
        return self.client.get_node(ua.NodeId("agent/" + agent + path, self.ns))

    def item(self, key, agent="mill"):
        return self.node(DEVICE + "/item/" + key, agent)

    def check(
        self,
        name,
        expected,
        actual,
        subject="mill",
        kind="recovery",
        ids=(),
        native=None,
        **extra,
    ):
        status = "pass" if actual == expected else "fail"
        row = dict(
            agent="mill",
            device="mill-01",
            subject=subject,
            kind=kind,
            scenario=self.step,
            check=name,
            expected=expected,
            actual=actual,
            status=status,
            vocabulary=[f"i={i}" for i in ids],
            **extra,
        )
        if native is not None:
            row["native"] = ET.tostring(native, encoding="unicode")
        if status == "fail":
            print(
                f"{self.step} {name}: expected {expected!r}, got {actual!r}", flush=True
            )
        self.checks.append(row)

    async def synced(self):
        await wait(self.node("/property/Connected"), True)
        await wait(self.node("/property/InstanceId"), self.machine.instance)
        await wait(self.node("/property/NextSequence"), len(self.machine.history) + 1)

    async def healthy_poll(self):
        # A successful /current alone does not prove the follower resumed /sample.
        # Wait for a new observation on the recovered cursor before the next fault.
        self.machine.push(
            "mill", "Events", "Block", "block", f"OK {self.machine.probes}"
        )
        await self.synced()

    async def start(self):
        self.ns = await self.client.get_namespace_index(INSTANCE)
        self.model = await self.client.get_namespace_index(MODEL)
        await wait(self.node("/property/Connected", "peer"), True)
        self.check(
            "Offline at startup",
            False,
            await self.node("/property/Connected").read_value(),
        )
        self.machine.online = True
        await self.synced()
        for op in ("probe", "current", "assets"):
            (self.output / f"mill-{op}.xml").write_text(read(self.machine, op))
        self.check(
            "Independent overlapping IDs",
            42.75,
            await self.item("temp", "peer").read_value(),
        )
        for key, expected in [("stock", 2604), ("jog", 2518)]:
            self.check(
                "HasMTSubClassType",
                [ua.NodeId(expected, self.model).to_string()],
                [
                    r.NodeId.to_string()
                    for r in await self.item(key).get_references(
                        refs=ua.NodeId(2683, self.model),
                        direction=ua.BrowseDirection.Forward,
                    )
                ],
                key,
                "item",
                [expected, 2683],
            )
        self.check(
            "ValuePrecision",
            "No fixed scale",
            "No fixed scale"
            if (await value(self.item("temp/property/ValuePrecision"))).StatusCode.name
            == "BadNodeIdUnknown"
            else "present",
            "temp",
            "policy",
            note="4 significant digits cannot specify a fixed decimal scale. Conversion remains open.",
        )
        self.events = await self.client.create_subscription(60)
        await self.events.subscribe_events(
            self.item("system"),
            ua.NodeId(4326, self.model),
            queuesize=64,
            where_clause_generation=False,
        )
        self.messages = await self.client.create_subscription(60)
        await self.messages.subscribe_events(
            self.node(DEVICE), ua.NodeId(2656, self.model), queuesize=16
        )
        self.ids = set()

    async def transition(self, level, code, text, previous, **attrs):
        self.step = level + " " + code
        xml = self.machine.condition(level, code, text, **attrs)
        (event,) = await take(self.events, OpcEvent)
        severity = {"Warning": 500, "Fault": 1000, "Normal": 0, "Unavailable": 0}[level]
        quality = "BadNotConnected" if level == "Unavailable" else "Good"
        expected = {
            "sourceName": "SystemCondition",
            "mtType": "SYSTEM",
            "mtSubtype": "",
            "clientUserId": "Mill",
            "conditionName": self.item("system/condition/" + code).nodeid.Identifier,
            "source": self.item("system").nodeid.to_string(),
            "text": text,
            "comment": text,
            "type": ua.NodeId(4326, self.model).to_string(),
            "time": iso(datetime.fromisoformat(xml.get("timestamp"))),
            "severity": severity,
            "lastSeverity": previous,
            "retain": severity > 0,
            "quality": quality,
            "active": "Active" if severity else "Inactive",
            "enabled": "Disabled" if level == "Unavailable" else "Enabled",
            "nativeCode": code,
            "nativeSeverity": attrs.get("nativeSeverity"),
            "qualifier": {"HIGH": 0, "LOW": 1}.get(attrs.get("qualifier")),
            "branch": ua.NodeId().to_string(),
            "condition": self.item("system/condition/" + code).nodeid.to_string(),
            "conditionClass": ua.NodeId(2423, self.model).to_string(),
            "mtSeverity": {500: 2, 1000: 0, 0: 1}[severity],
        }
        actual = dict(
            **fields(event),
            sourceName=event.SourceName,
            mtType=event.MTTypeName,
            mtSubtype=event.MTSubTypeName,
            clientUserId=event.ClientUserId,
            conditionName=event.ConditionName,
            comment=event.Comment.Text or "",
            lastSeverity=event.LastSeverity,
            retain=event.Retain,
            quality=event.Quality.name,
            active=event.ActiveState.Text,
            enabled=event.EnabledState.Text,
            nativeSeverity=event.NativeSeverity,
            qualifier=event.Qualifier,
            branch=event.BranchId.to_string(),
            condition=event.NodeId.to_string(),
            conditionClass=event.ConditionClassId.to_string(),
            mtSeverity=event.MTSeverity,
        )
        self.check(
            "Source DataItemId",
            "temp",
            event.DataItemId,
            "system",
            "event",
            [4326, 4327],
            xml,
        )
        ids = [
            2423,
            4326,
            2660,
            4328,
            4329,
            4330,
            4331,
            4336,
            2669,
            "2669:" + ("NORMAL" if level == "Unavailable" else level.upper()),
        ]
        if "nativeSeverity" in attrs:
            ids.append(4332)
        if "qualifier" in attrs:
            ids.extend([4333, 2668, "2668:" + attrs["qualifier"]])
        self.check(
            "Explicit Unavailable" if level == "Unavailable" else "Condition fields",
            expected,
            {k: actual[k] for k in expected},
            "system",
            "event",
            ids,
            xml,
            trace=actual,
        )
        self.check(
            "Distinct EventId",
            True,
            bool(event.EventId and event.EventId not in self.ids),
            "system",
            "event",
        )
        self.ids.add(event.EventId)
        return event

    async def refresh(self, events):
        if not self.condition_refresh:
            # Ignition owns the server-wide refresh handlers.
            return
        await self.client.get_node(ua.ObjectIds.ConditionType).call_method(
            ua.NodeId(ua.ObjectIds.ConditionType_ConditionRefresh),
            ua.UInt32(self.events.subscription_id),
        )

        def identity(e):
            return [
                e.NodeId.to_string(),
                e.EventId.hex(),
                iso(e.Time),
                e.Severity,
                e.Retain,
            ]

        begin, *body, end = await take(self.events, OpcEvent, len(events) + 2)
        self.check(
            "Condition refresh",
            [
                ua.ObjectIds.RefreshStartEventType,
                sorted(map(identity, events)),
                ua.ObjectIds.RefreshEndEventType,
            ],
            [
                begin.EventType.Identifier,
                sorted(map(identity, body)),
                end.EventType.Identifier,
            ],
            "system",
            "event",
            [4326],
        )

    async def conditions(self):
        await self.transition(
            "Warning", "W", "Motor warm", 0, nativeSeverity="1", qualifier="HIGH"
        )
        second = await self.transition(
            "Fault", "F", "Fan failure", 0, nativeSeverity="2", qualifier="LOW"
        )
        first = await self.transition(
            "Fault", "W", "Motor hot", 500, nativeSeverity="3", qualifier="HIGH"
        )
        await self.refresh([first, second])
        transient = await value(self.client.get_node(first.NodeId))
        self.check(
            "Condition event absent",
            "BadNodeIdUnknown",
            transient.StatusCode.name,
            "system",
            "event",
            [4326],
            node=first.NodeId.to_string(),
        )
        await self.transition("Normal", "F", "Fan restored", 1000)
        await self.refresh([first])
        await self.transition(
            "Unavailable",
            "W",
            "Sensor unplugged",
            1000,
            nativeSeverity="7",
            qualifier="LOW",
        )
        await self.refresh([])
        await self.transition("Unavailable", "U", "Offline", 0, nativeSeverity="8")
        self.machine.push("x", "Condition", "Normal", "system", "Back", type="SYSTEM")
        await self.transition("Warning", "D", "Coolant low", 0)
        await self.transition("Fault", "E", "Pump stuck", 0)
        self.step = "uncoded Normal"
        clear = self.machine.push(
            "x", "Condition", "Normal", "system", "All clear", type="SYSTEM"
        )
        cleared = await take(self.events, OpcEvent, 2)
        self.check(
            "Uncoded clear",
            [
                [key, previous, 0, False, None, clear.text]
                for key, previous in [("D", 500), ("E", 1000)]
            ],
            sorted(
                [
                    e.NodeId.Identifier.split("/")[-1],
                    e.LastSeverity,
                    e.Severity,
                    e.Retain,
                    e.NativeCode,
                    e.Message.Text,
                ]
                for e in cleared
            ),
            "system",
            "event",
            [4326],
            clear,
            trace=list(map(fields, cleared)),
        )
        await self.refresh([])
        for code in [None, "OP"]:
            self.step = "operator message"
            xml = self.machine.push(
                "mill",
                "Events",
                "Message",
                "message",
                "Inspect spindle",
                **({"nativeCode": code} if code else {}),
            )
            (msg,) = await take(self.messages, OpcEvent)
            self.check(
                "Message fields",
                [
                    ua.NodeId(2656, self.model).to_string(),
                    self.item("message").nodeid.to_string(),
                    code,
                    xml.text,
                    datetime.fromisoformat(xml.get("timestamp")).isoformat(),
                ],
                [
                    msg.EventType.to_string(),
                    msg.SourceNode.to_string(),
                    msg.NativeCode,
                    msg.Message.Text,
                    msg.Time.isoformat(),
                ],
                "message",
                "event",
                [2656, 2403, 2657] if code else [2656, 2403],
                xml,
                trace=fields(msg),
            )

    async def sample_rate(self, key, rate):
        prop = self.item(key + "/property/SampleRate")
        dv = await value(prop)
        self.check(
            "SampleRate",
            rate,
            dv.Value.Value if dv.StatusCode.is_good() else dv.StatusCode.name,
            key,
            "item",
            [2325],
            node=prop.nodeid.to_string(),
        )

    async def samples(self):
        self.step = "observation overrides declaration"
        await self.sample_rate("variable", 25.0)
        sub = await self.client.create_subscription(100)
        await sub.subscribe_data_change(
            self.item("series"), sampling_interval=0, queuesize=16
        )
        await take(sub, DataChangeEvent)
        for rate in [50, None]:
            xml = self.machine.push(
                "x",
                "Samples",
                "TemperatureTimeSeries",
                "series",
                "4 5 6" if rate else "7 8 9",
                sampleCount="3",
                **({"sampleRate": str(rate)} if rate else {}),
            )
            batch = await take(sub, DataChangeEvent, 3)
            last = datetime.fromisoformat(xml.get("timestamp"))
            expected = [
                [float(point), iso(last - timedelta(seconds=(2 - j) / (rate or 100)))]
                for j, point in enumerate(xml.text.split())
            ]
            self.check(
                "Timestamp spacing",
                expected,
                [
                    [n.value, iso(n.data.monitored_item.Value.SourceTimestamp)]
                    for n in batch
                ],
                "series",
                "subscription",
                [2325, 2429],
                xml,
            )
            await self.sample_rate("series", rate or 100)
        self.machine.push(
            "x",
            "Samples",
            "PathPositionTimeSeries",
            "vector",
            "1 2 3 4 5 6",
            sampleRate="50",
            sampleCount="2",
        )
        await self.synced()
        self.check(
            "Vector series",
            "BadDecodingError",
            (await value(self.item("vector"))).StatusCode.name,
            "vector",
            "policy",
            note="Unsupported vector time series must fail explicitly.",
        )
        self.machine.push(
            "mill", "Events", "PartCount", "count", "0", resetTriggered="SHIFT"
        )
        await self.synced()
        self.check(
            "ResetTriggeredReason",
            [0, True, 7],
            [
                (await self.item("count").read_value()),
                bool((await value(self.item("count"))).StatusCode.value & 0x4000),
                await self.item("count/property/ResetTriggeredReason").read_value(),
            ],
            "count",
            "item",
            [2355, 2636, "2636:SHIFT"],
        )
        (self.output / "mill-sample.xml").write_text(
            read(self.machine, "sample?from=1&count=128")
        )

    async def filters(self):
        """A different final value provides a barrier for checking suppressed repeats."""
        for trigger, expected in (
            (ua.DataChangeTrigger.StatusValue, 1),
            (ua.DataChangeTrigger.StatusValueTimestamp, 3),
        ):
            self.step = trigger.name
            sub = await self.client.create_subscription(100)
            for handle, key in enumerate(["block", "variable"], 1):
                params = ua.MonitoringParameters(
                    ClientHandle=handle,
                    SamplingInterval=0,
                    QueueSize=16,
                    DiscardOldest=True,
                    Filter=ua.DataChangeFilter(Trigger=trigger),
                )
                request = ua.MonitoredItemCreateRequest(
                    ItemToMonitor=ua.ReadValueId(
                        NodeId=self.item(key).nodeid, AttributeId=ua.AttributeIds.Value
                    ),
                    MonitoringMode=ua.MonitoringMode.Reporting,
                    RequestedParameters=params,
                )
                (result,) = await sub.create_monitored_items([request])
                if isinstance(result, ua.StatusCode):
                    result.check()
            await take(sub, DataChangeEvent, 2)
            for block in ["G01", "G01", "G01", "END"]:
                self.machine.push("mill", "Events", "Block", "block", block)
            self.machine.push(
                "x",
                "Samples",
                "TemperatureTimeSeries",
                "variable",
                "4 4 4 5",
                sampleCount="4",
                sampleRate="10",
            )
            changes = {"block": [], "variable": []}
            async with asyncio.timeout(8):
                async for item in sub:
                    if not isinstance(item, DataChangeEvent):
                        continue
                    key = item.node.nodeid.Identifier.split("/")[-1]
                    changes[key].append(
                        [
                            item.value,
                            iso(item.data.monitored_item.Value.SourceTimestamp),
                        ]
                    )
                    if (
                        changes["block"]
                        and changes["block"][-1][0] == "END"
                        and changes["variable"]
                        and changes["variable"][-1][0] == 5
                    ):
                        break
            for key, check, point, end, ident in [
                ("block", "Discrete timestamps", "G01", "END", 2363),
                ("variable", "Series timestamps", 4.0, 5.0, 2325),
            ]:
                rows = changes[key]
                self.check(
                    check,
                    [[point] * expected + [end], expected + 1],
                    [[r[0] for r in rows], len({r[1] for r in rows})],
                    key,
                    "subscription",
                    [ident],
                    trace=rows,
                )
            await sub.delete()

        self.step = "queued sampling"
        sub = await self.client.create_subscription(100)
        await sub.subscribe_data_change(
            self.item("block"),
            sampling_interval=0,
            queuesize=1,
            monitoring=ua.MonitoringMode.Sampling,
        )
        for n in range(10):
            self.machine.push("mill", "Events", "Block", "block", f"N{n}")
        await self.synced()
        await sub.set_monitoring_mode(ua.MonitoringMode.Reporting)
        (last,) = await take(sub, DataChangeEvent)
        self.check("One-entry queue", "N9", last.value, "block", "subscription", [2363])
        await sub.set_monitoring_mode(ua.MonitoringMode.Disabled)
        self.machine.push("mill", "Events", "Block", "block", "N10")
        await self.synced()
        await sub.set_monitoring_mode(ua.MonitoringMode.Reporting)
        (last,) = await take(sub, DataChangeEvent)
        self.check("Re-enable", "N10", last.value, "block", "subscription", [2363])
        periodic = await self.client.create_subscription(150)
        await periodic.subscribe_data_change(
            self.item("variable"), sampling_interval=100, queuesize=1
        )
        await take(periodic, DataChangeEvent)
        self.machine.push(
            "x",
            "Samples",
            "TemperatureTimeSeries",
            "variable",
            "10 11 12",
            sampleCount="3",
            sampleRate="5",
        )
        async with asyncio.timeout(8):
            async for n in periodic:
                if isinstance(n, DataChangeEvent) and n.value == 12:
                    self.check(
                        "Periodic final point",
                        12.0,
                        n.value,
                        "variable",
                        "subscription",
                        [2325],
                    )
                    break

    async def failure(self, subscription, case):
        self.step = case
        machine = self.machine
        count = machine.probes
        if case == "disconnect":
            # EM-12 is replaced during the outage. The recorded tool survives it.
            key = machine.mazak.attrib["assetId"]
            counter = self.node(
                f"/asset/{key}/LifeCycle/CuttingItems/CuttingItem/1/ItemLife/MINUTES"
            )
            minutes = float(machine.mazak.findtext(".//{*}ItemLife[@type='MINUTES']"))
            await wait(counter, minutes)
        with machine.lock:
            if case == "disconnect":
                machine.online = False
            elif case == "restart":
                machine.instance += 1
            else:
                machine.fault = case
            machine.push("x", "Samples", "Temperature", "temp", str(50 + count))
            if case == "overrun":
                machine.push("x", "Samples", "Temperature", "temp", str(50 + count))
        await self.notification(subscription, "BadNoCommunication", None)
        if case == "disconnect":
            lost = await wait(counter, None, status="BadNoCommunication")
            events = await take(self.events, OpcEvent, 2)
            self.check(
                "Disabled on loss",
                [(k, "BadNoCommunication", False, "") for k in ["A", "B"]],
                sorted(
                    (
                        e.NodeId.Identifier.split("/")[-1],
                        e.Quality.name,
                        e.Retain,
                        e.Message.Text or "",
                    )
                    for e in events
                ),
                "system",
                "event",
                [4326],
            )
            self.peer.push("x", "Samples", "Temperature", "temp", "18.5")
            await wait(self.item("temp", "peer"), 18.5)
            self.check(
                "Peer during loss",
                18.5,
                await self.item("temp", "peer").read_value(),
                "temp",
            )
            machine.asset = "EM-99"
            machine.push(
                "mill",
                "Events",
                "AssetChanged",
                "tool",
                "EM-99",
                assetType="CuttingTool",
            )
            machine.push("x", "Condition", "Normal", "system", "Reset", type="SYSTEM")
            machine.condition("Warning", "C", "New alarm")
            machine.online = True
        await self.synced()
        await self.notification(subscription, "Good", float(50 + count))
        self.check("Re-probed", True, machine.probes > count)
        await self.healthy_poll()
        if case == "disconnect":
            recovered = await wait(counter, minutes)
            self.check(
                "Tool life across communication loss",
                [
                    "BadNoCommunication",
                    "Good",
                    "Double",
                    minutes,
                    iso(datetime.fromisoformat(machine.mazak.attrib["timestamp"])),
                ],
                [
                    lost.StatusCode.name,
                    recovered.StatusCode.name,
                    recovered.Value.VariantType.name,
                    recovered.Value.Value,
                    iso(recovered.SourceTimestamp),
                ],
                key,
                "asset",
                node=counter.nodeid.to_string(),
                fixture="mill-assets.xml",
            )
            (restored,) = await take(self.events, OpcEvent)
            self.check(
                "Restored condition",
                ["C", 500, True],
                [restored.NativeCode, restored.Severity, restored.Retain],
                "system",
                "event",
                [4326],
            )
            await self.refresh([restored])
            await wait(self.node("/asset/EM-99/property/AssetId"), "EM-99")
            refs = await self.node(DEVICE).get_references(
                refs=ua.NodeId(2672, self.model), direction=ua.BrowseDirection.Forward
            )
            self.check(
                "Asset replacement",
                ["agent/mill/asset/EM-99"],
                [r.NodeId.Identifier for r in refs],
                "EM-99",
                "asset",
                [2672],
            )
            await wait(
                self.node("/asset/EM-12/property/Xml"), None, status="BadNodeIdUnknown"
            )
            machine.push("x", "Condition", "Normal", "system", "Reset", type="SYSTEM")
            await take(self.events, OpcEvent)
            await self.refresh([])

    async def notification(self, sub, status, expected):
        trace = []
        async with asyncio.timeout(10):
            async for change in sub:
                if isinstance(change, DataChangeEvent):
                    dv = change.data.monitored_item.Value
                    trace.append([dv.StatusCode.name, change.value])
                    if trace[-1] == [status, expected]:
                        self.check(
                            "Retained monitored item",
                            [status, expected],
                            trace[-1],
                            "temp",
                            "subscription",
                            [2325],
                            trace=trace,
                        )
                        return
        raise RuntimeError("Missing data change")

    async def generation(self, sub):
        self.machine.switch()
        changed = self.machine.revision % 2
        self.step = f"revision {self.machine.revision}"
        await self.synced()
        await self.notification(sub, "BadNoCommunication", None)
        await self.notification(
            sub, "Good", float(self.machine.current["temp", None][2].text)
        )
        checks = [
            ("/device/aux-01/property/XmlId", bool(changed)),
            (DEVICE + "/component/z/property/XmlId", bool(changed)),
            (DEVICE + "/item/zpos/property/XmlId", bool(changed)),
            (DEVICE + "/component/y/property/XmlId", not changed),
            (DEVICE + "/item/ypos/property/XmlId", not changed),
        ]
        for path, present in checks:
            self.check(
                "Model membership",
                "Good" if present else "BadNodeIdUnknown",
                (await value(self.node(path))).StatusCode.name,
                path,
            )
        self.check(
            "Changed precision",
            6 if changed else 4,
            await self.item("temp/property/SignificantDigits").read_value(),
        )
        self.check(
            "Changed vocabulary",
            "AUTOMATIC" if changed else "ACTIVE",
            await self.item("execution/property/ValueAsText").read_value(),
        )
        table = await self.item("execution/property/EnumStrings").read_value()
        self.check(
            "Replaced enum labels",
            bool(changed),
            "AUTOMATIC" in [v.Text for v in table],
        )
        links = await self.node(DEVICE + "/component/axes").get_references(
            refs=ua.NodeId(2672, self.model), direction=ua.BrowseDirection.Forward
        )
        self.check(
            "No stale or duplicate links",
            sorted(
                [
                    self.item("temp").nodeid.Identifier,
                    self.node(DEVICE + "/component/x").nodeid.Identifier,
                ]
            ),
            sorted(r.NodeId.Identifier for r in links),
        )
        refs = await self.client.nodes.server.get_references(
            refs=ua.ObjectIds.HasNotifier, direction=ua.BrowseDirection.Forward
        )
        ours = [
            r.NodeId.Identifier
            for r in refs
            if str(r.NodeId.Identifier).startswith("agent/mill/")
        ]
        self.check("No orphan notifiers", 1 + changed, len(ours))
        await self.healthy_poll()

    async def recovery(self, proc, cycles, capture):
        sub = await self.client.create_subscription(75)
        await sub.subscribe_data_change(
            self.item("temp"), sampling_interval=0, queuesize=128
        )
        await take(sub, DataChangeEvent)
        await self.transition("Warning", "A", "First", 0)
        await self.transition("Fault", "B", "Second", 0)
        for case in ("disconnect", "restart", "gap", "overrun", "malformed"):
            await self.failure(sub, case)
        capture["resources"] = []
        for cycle in range(cycles):
            await self.generation(sub)
            await self.generation(sub)
            if proc is not None and cycle in {0, cycles // 2, cycles - 1}:
                capture["resources"].append(
                    await asyncio.to_thread(resources, proc.pid, cycle + 1)
                )
        if proc is not None:
            first, last = capture["resources"][0], capture["resources"][-1]
            self.check("Reader threads", first["readers"], last["readers"])
            self.check("Retained device graphs", first["graphs"], last["graphs"])
            self.check("Retained readings", first["readings"], last["readings"])
        capture["resynchronizations"] = self.machine.probes
        await self.refresh([])


def resources(pid, cycle):
    # Collect live instances only on the Java child we started. Count after GC,
    # while back on the same model generation and with the same subscriptions.
    import subprocess

    def jcmd(action):
        return subprocess.check_output(
            ["jcmd", str(pid), action], text=True, timeout=25
        )

    rows = jcmd("GC.class_histogram").splitlines()

    def live(name):
        return sum(int(r.split()[1]) for r in rows if r.endswith("." + name))

    return {
        "cycle": cycle,
        "liveBytes": int(rows[-1].split()[-1]),
        "graphs": live("DeviceGraph"),
        "readings": live("Reading"),
        "readers": jcmd("Thread.print").count('"mtconnect-'),
    }


async def exercise(output, cycles, machine, peer, endpoint, proc=None, jar=None):
    start = time.monotonic()
    async with Client(endpoint) as client:
        audit = Run(client, machine, peer, output, condition_refresh=proc is not None)
        capture = {
            "host": "standalone" if proc is not None else "ignition",
            "complete": False,
            "scenario": "controlled HTTP",
            "endpoint": endpoint,
            "capturedAt": datetime.now(UTC).isoformat(),
            "modelRevision": "2.00.01",
            "asyncua": version("asyncua"),
            "cycles": cycles,
        }
        if jar is not None:
            capture["artifacts"] = {
                p.name: sha256(p.read_bytes()).hexdigest()
                for p in [jar, *sorted((jar.parent / "lib").glob("mtconnect-*.jar"))]
            }
        else:
            capture["excluded"] = [
                "server-wide ConditionRefresh",
                "standalone JVM diagnostics",
            ]
        try:
            await audit.start()
            await extra(audit)
            await audit.conditions()
            await audit.samples()
            await audit.filters()
            if cycles:
                await audit.recovery(proc, cycles, capture)
            capture["complete"] = True
        except Exception as error:
            audit.check("Scenario completed", True, repr(error))
            raise
        finally:
            capture["seconds"] = round(time.monotonic() - start, 2)
            (output / "behavior-checks.json").write_text(
                json.dumps(audit.checks, indent=2)
            )
            (output / "behavior-capture.json").write_text(json.dumps(capture, indent=2))
    failures = sum(c["status"] == "fail" for c in audit.checks)
    print(f"{len(audit.checks)} checks, {failures} failures in {capture['seconds']}s")
    if failures:
        raise SystemExit(1)


async def run(output, cycles, jar):
    output.mkdir(parents=True, exist_ok=True)
    with (
        source(False) as machine,
        source() as peer,
        gateway(
            {"mill": machine.url, "peer": peer.url}, output / "behavior.log", jar=jar
        ) as (endpoint, proc),
    ):
        await exercise(output, cycles, machine, peer, endpoint, proc, jar)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("target/capture"))
    parser.add_argument("--cycles", type=int, default=4)
    parser.add_argument("--jar", type=Path, default=JAR)
    asyncio.run(run(**vars(parser.parse_args())))
