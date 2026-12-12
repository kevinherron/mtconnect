# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Drive the local mill and compare XML with live OPC UA event and data notifications."""

import argparse
import asyncio
import json
from datetime import datetime, timedelta
from pathlib import Path
from urllib.request import Request, urlopen
from xml.etree import ElementTree as ET

from asyncua import Client, ua
from asyncua.common.subscription import DataChangeEvent, OpcEvent

SOURCE = "http://127.0.0.1:15003"
DEVICE = "agent/fixture/device/mill-01"
COMPANION = "http://opcfoundation.org/UA/MTConnect/v2/"
DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "target/events.json"


def fetch(path, *, post=False):
    request = Request(SOURCE + "/" + path)
    if post:
        request.method = "POST"
        request.add_header("X-Fixture", "mill")
    with urlopen(request, timeout=5) as response:
        return response.read()


def state(step=None):
    return json.loads(fetch("state/" + step, post=True) if step else fetch("state"))


def advance(step):
    """Keep the MTConnect documents independent of the fixture's Python implementation."""
    cursor = state()["lastSequence"] + 1
    result = state(step)
    batch = ET.fromstring(fetch(f"sample?from={cursor}"))
    assert (
        int(batch.find("{*}Header").get("nextSequence")) == result["lastSequence"] + 1
    )
    return {item.get("dataItemId"): item for item in batch.findall(".//*[@dataItemId]")}


def utc(value):
    precision = "microseconds" if value.microsecond % 1000 else "milliseconds"
    return value.isoformat(timespec=precision).replace("+00:00", "Z")


def display(value):
    return value.to_string() if isinstance(value, ua.NodeId) else str(value)


class Capture:
    def __init__(self, endpoint):
        self.records = []
        self.checks = []
        self.output = {
            "endpoint": endpoint,
            "agent": SOURCE,
            "records": self.records,
            "checks": self.checks,
        }
        self.active = {}

    def compare(self, name, expected, actual):
        status = "pass" if expected == actual else "fail"
        self.checks.append(
            {
                "name": name,
                "expected": display(expected),
                "actual": display(actual),
                "status": status,
            }
        )
        if status == "fail":
            print(f"{name}: expected {expected!r}, received {actual!r}")

    def event(self, event, source):
        message = event.EventType == self.message_type
        item = "message" if message else "system"
        xml = source[item]
        kind = xml.tag.split("}")[-1]
        condition = "" if message else event.NodeId.to_string()
        label = kind if kind != "Normal" else f"Normal {condition.split('/')[-1]}"
        record = {
            "kind": kind,
            "source": event.SourceName,
            "sourceNode": event.SourceNode.to_string(),
            "sequence": xml.get("sequence"),
            "time": utc(event.Time),
            "received": utc(event.ReceiveTime),
            "eventId": event.EventId.hex(),
            "eventType": event.EventType.to_string(),
            "severity": str(event.Severity),
            "message": event.Message.Text,
        }
        self.compare(
            label + " type",
            self.message_type if message else self.condition_type,
            event.EventType,
        )
        self.compare(label + " source", self.item(item).nodeid, event.SourceNode)
        self.compare(label + " timestamp", xml.get("timestamp"), record["time"])
        self.compare(label + " message", xml.text, event.Message.Text)
        self.compare(
            label + " severity",
            {"Message": 1, "Warning": 500, "Fault": 1000, "Normal": 0}[kind],
            event.Severity,
        )
        if not message:
            code = xml.get("nativeCode")
            self.compare(label + " native code", code, event.NativeCode)
            self.compare(label + " retained", kind != "Normal", event.Retain)
            self.compare(label + " quality", "Good", event.Quality.name)
            self.compare(
                label + " active state",
                "Active" if code else "Inactive",
                event.ActiveState.Text,
            )
            if code:
                self.compare(
                    label + " condition ID",
                    self.item("system").nodeid.to_string() + "/condition/" + code,
                    condition,
                )
                self.active[condition] = event.Severity
            else:
                self.compare(
                    label + " original condition", True, condition in self.active
                )
                self.compare(
                    label + " prior severity",
                    self.active.pop(condition, None),
                    event.LastSeverity,
                )
            record.update(
                conditionId=condition,
                nativeCode=event.NativeCode or "",
                lastSeverity=str(event.LastSeverity),
                retain=str(event.Retain).lower(),
                quality=event.Quality.name,
                activeState=event.ActiveState.Text,
            )
        self.records.append(record)

    def data(self, change, xml, expected, time, kind):
        value = change.data.monitored_item.Value
        record = {
            "kind": kind,
            "sequence": xml.get("sequence"),
            "sourceNode": change.node.nodeid.to_string(),
            "source": "PartCount"
            if kind == "Reset"
            else "AverageTemperatureTimeSeries",
            "time": utc(value.SourceTimestamp),
            "received": utc(value.ServerTimestamp),
            "value": str(change.value),
            "status": f"0x{value.StatusCode.value:08X}",
        }
        self.compare(kind + " value", expected, change.value)
        self.compare(kind + " source time", time, record["time"])
        self.compare(
            kind + " status bits",
            "0x00004000" if kind == "Reset" else "0x00000000",
            record["status"],
        )
        self.records.append(record)

    def node(self, path):
        return self.client.get_node(ua.NodeId(path, self.instances))

    def item(self, item):
        return self.node(DEVICE + "/item/" + item)

    async def synchronized(self, expected):
        async with asyncio.timeout(45):
            while True:
                diagnostics = ["Connected", "InstanceId", "NextSequence", "AssetCount"]
                status = [
                    self.node("agent/fixture/property/" + key) for key in diagnostics
                ]
                values = [
                    await node.read_data_value(raise_on_bad_status=False)
                    for node in status
                ]
                if all(v.StatusCode.is_good() for v in values) and [
                    v.Value.Value for v in values
                ] == [True, expected["instanceId"], expected["lastSequence"] + 1, 1]:
                    return
                await asyncio.sleep(0.2)

    async def collect(self, subscription, count):
        items = []
        async with asyncio.timeout(15):
            async for notification in subscription:
                if isinstance(notification, (DataChangeEvent, OpcEvent)):
                    items.append(notification)
                if len(items) == count:
                    return items
        raise RuntimeError("The OPC UA subscription ended early")

    async def run(self, client):
        self.client = client
        self.instances = await client.get_namespace_index("urn:mtconnect:instances")
        companion = await client.get_namespace_index(COMPANION)
        self.message_type = ua.NodeId(2656, companion)
        self.condition_type = ua.NodeId(4326, companion)

        initial = state()
        if initial["state"] != "ready":
            raise RuntimeError(
                "Start at ready. Use python3 interop/mill/agent.py ready"
            )
        await self.synchronized(initial)
        subscription = await client.create_subscription(100)
        await subscription.subscribe_events(
            sourcenode=self.node(DEVICE),
            evtypes=[self.condition_type, self.message_type],
            queuesize=32,
        )
        await subscription.subscribe_data_change(
            [self.item("count"), self.item("series")], sampling_interval=0, queuesize=32
        )
        initial_data = await self.collect(subscription, 2)
        self.compare(
            "Initial samples", [42.75, 148], sorted(n.value for n in initial_data)
        )
        try:
            for step, size, active in (
                ("warning", 1, ["T01"]),
                ("fault", 2, ["F02", "T01"]),
                ("clear", 2, []),
            ):
                batch = await asyncio.to_thread(advance, step)
                for notification in await self.collect(subscription, size):
                    self.event(notification.event, batch)
                codes = await self.item("system/property/ActiveCodes").read_value()
                self.compare(step + " active codes", active, sorted(codes))
            self.compare("Remaining retained conditions", 0, len(self.active))
            self.compare(
                "Unique event IDs",
                5,
                len({record["eventId"] for record in self.records}),
            )

            reset = (await asyncio.to_thread(advance, "reset"))["count"]
            (change,) = await self.collect(subscription, 1)
            self.compare("Reset source", self.item("count"), change.node)
            self.data(change, reset, int(reset.text), reset.get("timestamp"), "Reset")
            reason = await self.item("count/property/ResetTriggeredReason").read_value()
            self.compare(
                "Reset reason (SHIFT = 7)",
                reset.get("resetTriggered"),
                {7: "SHIFT"}.get(reason, reason),
            )
            self.records[-1]["resetTriggered"] = f"SHIFT ({reason})"

            series = (await asyncio.to_thread(advance, "series"))["series"]
            values = [float(number) for number in series.text.split()]
            last = datetime.fromisoformat(series.get("timestamp"))
            rate = float(series.get("sampleRate"))
            self.compare(
                "Series sample count", int(series.get("sampleCount")), len(values)
            )
            for i, change in enumerate(await self.collect(subscription, len(values))):
                self.compare("Series source", self.item("series"), change.node)
                timestamp = last - timedelta(seconds=(len(values) - 1 - i) / rate)
                self.data(change, series, values[i], utc(timestamp), f"Point {i + 1}")
            duration = await self.item("series/property/Duration").read_value()
            self.compare(
                "Duration (ms)", float(series.get("duration")) * 1000, duration
            )

            # Keep the original envelope and element order. A single sequence may
            # account for several UA notifications, e.g. the two clears or three points.
            raw = await asyncio.to_thread(fetch, "sample?from=12&count=6")
            self.output["xml"] = raw.decode("utf-8")
        finally:
            ready = await asyncio.to_thread(state, "ready")
            await self.synchronized(ready)
            self.compare("Restored count", 148, await self.item("count").read_value())
            self.compare(
                "Restored sample", 42.75, await self.item("series").read_value()
            )


async def main(endpoint, output):
    capture = Capture(endpoint)
    client = Client(endpoint)
    client.session_timeout = 120_000
    async with client:
        await capture.run(client)
    failed = sum(check["status"] == "fail" for check in capture.checks)
    if failed:
        raise AssertionError(
            f"{failed} failed comparisons. Leaving previous evidence untouched."
        )
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(
        json.dumps(capture.output, indent=2) + "\n",
        encoding="utf-8",
    )
    print(
        f"{len(capture.records)} notifications, {len(capture.checks)} checks passed. Wrote {output}"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", default="opc.tcp://127.0.0.1:14840/mtconnect")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    asyncio.run(main(**vars(parser.parse_args())))
