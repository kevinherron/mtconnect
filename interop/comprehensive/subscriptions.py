# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Verify post-subscription changes on the private reference and modern agents."""

import argparse
import asyncio
import os
from collections import Counter, defaultdict
from pathlib import Path
from xml.etree import ElementTree as ET

from asyncua import Client, ua
from asyncua.common.subscription import DataChangeEvent

import catalog
import simulation
from cpp_transitions import own_container
from expectations import Vocabulary, graph, instant, observations, unavailable
from verify import (
    DEFAULT_ENDPOINT,
    Checks,
    document_identity,
    download,
    provenance,
    results,
    save,
    synchronized,
)
from wire import Wire, render

AGENTS = ("reference", "modern")


def alternate(node, original):
    """Choose a changed stimulus. The native responses supply comparison values."""
    if node.datatype == "MessageDataType":
        return "CHG|Check coolant"
    if node.datatype == "ThreeSpaceSampleDataType":
        return "4.25 5 6"
    if node.datatype == "Double":
        return str(float(original) + (5 if node.subject == "temperature" else 0.5))
    if node.datatype == "Int32" or original.isdigit():
        return str(int(original) + 1)
    return {
        "clock_time": "2026-01-01T00:00:01Z",
        "block": "G01 X2",
        "coupled_axes": "X",
        "program": "rough.nc",
        "tool_asset_id": "EM-13",
        "work_offset": "G55",
    }.get(node.subject, original + "-2")


async def watch(subscription, nodes):
    requests = []
    for index, node in enumerate(nodes, 1):
        requests.append(
            ua.MonitoredItemCreateRequest(
                ItemToMonitor=ua.ReadValueId(
                    NodeId=node, AttributeId=ua.AttributeIds.Value
                ),
                MonitoringMode=ua.MonitoringMode.Reporting,
                RequestedParameters=ua.MonitoringParameters(
                    ClientHandle=index,
                    SamplingInterval=0,
                    QueueSize=8,
                    DiscardOldest=True,
                    Filter=ua.DataChangeFilter(
                        Trigger=ua.DataChangeTrigger.StatusValue
                    ),
                ),
            )
        )
    for offset in range(0, len(requests), 48):
        for result in await subscription.create_monitored_items(
            requests[offset : offset + 48]
        ):
            if isinstance(result, ua.StatusCode):
                result.check()


async def receive(subscription, expected):
    """Preserve per-node order. Independent items can arrive in any order."""
    pending = Counter(expected)
    delivered = defaultdict(list)
    try:
        async with asyncio.timeout(12):
            async for event in subscription:
                if not isinstance(event, DataChangeEvent):
                    continue
                node = event.node.nodeid
                if node not in pending:
                    raise AssertionError(f"Unexpected or repeated change for {node}")
                pending[node] -= 1
                if not pending[node]:
                    del pending[node]
                delivered[node].append(event.data.monitored_item.Value)
                if not pending:
                    return delivered
    except TimeoutError as error:
        raise AssertionError(
            f"Missing notifications: {sorted(render(n) for n in pending)}"
        ) from error
    raise AssertionError("Subscription closed during delivery")


async def current(url, stamps):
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


async def exercise(checks, capture, agent, output):
    wire = checks.wire
    url = simulation.endpoints()[agent]
    body = await asyncio.to_thread(download, url, "probe")
    (output / f"subscriptions-{agent}-probe.xml").write_bytes(body)
    probe = ET.fromstring(body)
    info = document_identity(probe, agent, body)
    capture["agents"].append(info)
    catalog_nodes = graph(agent, probe, ET.Element("MTConnectAssets"), wire.vocabulary)
    signals = simulation.Machine(agent).values
    items = {
        n.subject: n
        for n in catalog_nodes.values()
        if n.kind == "item"
        and n.subject in signals
        and n.datatype
        and n.source.get("representation") not in ("TIME_SERIES", "TABLE", "DATA_SET")
    }
    enums = dict(simulation.enum_steps(agent))
    if not items or not enums[0].keys() <= items.keys():
        raise ValueError(f"Probe does not contain expected signals on {agent}")
    scalar = {
        k: alternate(n, signals[k]) for k, n in items.items() if k not in enums[0]
    }
    ids = {key: wire.instance(node.path) for key, node in items.items()}

    async def applied(header):
        await synchronized(
            wire, agent, int(info["instanceId"]), int(header.get("nextSequence"))
        )

    _, header, _ = await current(url, {})
    await applied(header)
    subscription = await wire.client.create_subscription(100)
    info.update(monitored=len(ids), subscription=subscription.subscription_id)

    async def compare(step, stamps):
        nonlocal header
        first = header.get("nextSequence")
        filename = f"subscriptions-{agent}-{step}.xml"
        raw, header, emitted = await current(url, stamps)
        (output / filename).write_bytes(raw)
        await applied(header)
        expected = {key: [emitted[key]] for key in stamps}
        if step == "reset":
            # Restoring availability can reset a counter to its InitialValue
            # before its next reported value. Verify both in sequence order.
            filename = f"subscriptions-{agent}-reset-sample.xml"
            raw = await asyncio.to_thread(
                download, url, f"sample?from={first}&count=512"
            )
            (output / filename).write_bytes(raw)
            samples = observations(ET.fromstring(raw))
            expected = {key: samples[items[key].device, key] for key in stamps}
            for key, group in expected.items():
                if not group or group[-1].get("sequence") != emitted[key].get(
                    "sequence"
                ):
                    raise AssertionError(f"Incomplete reset history for {key}")
        changes = await receive(
            subscription, (ids[k] for k, group in expected.items() for _ in group)
        )
        for key, group in expected.items():
            for index, (obs, value) in enumerate(
                zip(group, changes[ids[key]], strict=True)
            ):
                node = items[key]
                # Feed only the monitored DataValue through the same independent
                # decoder as a Read. No value lookup can replace a lost Publish.
                wire.data[ids[key]]["Value"] = value
                start = len(checks.records)
                checks.observation(node, [obs], {})
                for row in checks.records[start:]:
                    row.update(
                        kind="subscription",
                        scenario=f"publish-{step}-{index}",
                        fixture=filename,
                        subscription=subscription.subscription_id,
                        meaningful=not unavailable(obs),
                    )
                    if row["check"] == "Value":
                        row["trace"] = [
                            {
                                "sequence": int(obs.get("sequence")),
                                "sourceTime": render(value.SourceTimestamp),
                                "status": value.StatusCode.name,
                                "value": row["actual"],
                            }
                        ]

    try:
        await watch(subscription, ids.values())
        # Drain all initial reports before sending anything. Only subsequent
        # changes can earn subscription coverage.
        await receive(subscription, ids.values())
        stamps = {}
        for key, value in scalar.items():
            stamps[key] = await asyncio.to_thread(
                simulation.send, agent, f"{key}|{value}"
            )
        await compare("scalar", stamps)
        for ordinal, planned in enums.items():
            if ordinal:
                stamp = await asyncio.to_thread(
                    simulation.step, agent, f"enum{ordinal}"
                )
                await compare(f"enum{ordinal}", dict.fromkeys(planned, stamp))
        stamp = await asyncio.to_thread(simulation.step, agent, "reset")
        await compare("reset", dict.fromkeys(items, stamp))
    except Exception:
        await asyncio.to_thread(simulation.step, agent, "reset")
        raise
    finally:
        await subscription.delete()


async def run(args):
    own_container(args.project, "adapter", simulation.CONTROL_PORT)
    for agent in AGENTS:
        own_container(
            args.project, agent, simulation.endpoints()[agent].rsplit(":", 1)[1]
        )
    args.output.mkdir(parents=True, exist_ok=True)
    model = catalog.build()
    async with Client(args.endpoint) as client:
        wire = Wire(client, await client.get_namespace_array(), Vocabulary(model))
        capture = provenance(client, model, "subscriptions", "standalone")
        capture.update(
            namespaces=wire.namespaces,
            project=args.project,
            trigger="StatusValue",
            samplingInterval=0,
            queueSize=8,
            publishingInterval=100,
            complete=False,
        )
        checks = Checks(wire)
        try:
            for agent in AGENTS:
                await exercise(checks, capture, agent, args.output)
            capture["complete"] = True
        except Exception as error:
            checks.records.append(
                {
                    "agent": agent,
                    "kind": "subscription",
                    "subject": agent,
                    "node": agent,
                    "check": "Publish scenario completed",
                    "scenario": "subscriptions",
                    "expected": True,
                    "actual": repr(error),
                    "status": "fail",
                }
            )
            raise
        finally:
            save(args.output / "subscriptions-capture.json", capture)
            save(args.output / "subscriptions-checks.json", checks.records)
        results(checks.records)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT)
    parser.add_argument(
        "--project", default=os.getenv("COMPOSE_PROJECT_NAME", "mtverify-interop")
    )
    asyncio.run(run(parser.parse_args()))
