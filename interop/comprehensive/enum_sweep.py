# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Exercise the *local simulator's* enum steps, comparing all emitted values on UA."""

import argparse
import asyncio
from pathlib import Path
from urllib.parse import urlsplit
from xml.etree import ElementTree as ET

from asyncua import Client

import catalog
import simulation
from expectations import Vocabulary, graph, observations, unavailable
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
from wire import Wire


async def snapshot(address, planned):
    """The SHDR control acknowledgement precedes agent processing. Await native evidence."""
    deadline = asyncio.get_running_loop().time() + 15
    while True:
        raw = await asyncio.to_thread(download, address, "current")
        current = ET.fromstring(raw)
        emitted = {key: obs[-1] for (_, key), obs in observations(current).items()}
        missing = {
            key: text
            for key, text in planned.items()
            if key not in emitted or emitted[key].text != text
        }
        if not missing:
            return current, emitted, raw
        if asyncio.get_running_loop().time() >= deadline:
            raise TimeoutError(f"Agent {address} did not emit these values: {missing}")
        await asyncio.sleep(0.05)


async def sweep(client, agents, output, host="standalone"):
    output.mkdir(parents=True, exist_ok=True)
    model = catalog.build()
    capture = provenance(client, model, "enum-sweep", host)
    w = Wire(client, await client.get_namespace_array(), Vocabulary(model))
    capture.update(namespaces=w.namespaces, complete=False)
    save(output / "enum-capture.json", capture)
    checks = Checks(w)
    for agent, url in agents.items():
        body = await asyncio.to_thread(download, url, "probe")
        (output / f"{agent}-enum-probe.xml").write_bytes(body)
        probe = ET.fromstring(body)
        info = document_identity(probe, agent, body)
        capture["agents"].append(info)
        nodes = graph(agent, probe, ET.Element("MTConnectAssets"), w.vocabulary)
        items = {n.subject: n for n in nodes.values() if n.kind == "item"}
        plan = dict(simulation.enum_steps(agent))
        try:
            for step, expected in plan.items():
                await asyncio.to_thread(simulation.step, agent, f"enum{step}")
                current, emitted, raw = await snapshot(url, expected)
                filename = f"{agent}-enum{step}.xml"
                (output / filename).write_bytes(raw)
                seq = int(current.find("{*}Header").attrib["nextSequence"])
                await synchronized(w, agent, int(info["instanceId"]), seq)
                await w.read(
                    (w.instance(path), "Value")
                    for key in expected
                    for path in [items[key].path, items[key].prop("ValueAsText")]
                )
                start = len(checks.records)
                for key in expected:
                    item, obs = items[key], emitted[key]
                    checks.observation(item, [obs], {})
                    if not unavailable(obs):
                        checks.compare(
                            item,
                            "ValueAsText",
                            obs.text,
                            w.value(w.instance(item.prop("ValueAsText"))),
                        )
                for record in checks.records[start:]:
                    record.update(scenario=f"enum{step}", fixture=filename)
                save(output / "enum-checks.json", checks.records)
                save(output / "enum-capture.json", capture)
        finally:
            await asyncio.to_thread(simulation.step, agent, "reset")
            reset, _, _ = await snapshot(url, plan[0])
            seq = int(reset.find("{*}Header").attrib["nextSequence"])
            await synchronized(w, agent, int(info["instanceId"]), seq)
    save(output / "enum-capture.json", dict(capture, complete=True))
    return checks.records


async def run(args):
    agents = {
        "reference": f"http://127.0.0.1:{args.reference_port}",
        "modern": f"http://127.0.0.1:{args.modern_port}",
    }
    async with Client(args.endpoint) as client:
        return await sweep(client, agents, args.output, args.host)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    for name in ("reference", "modern"):
        parser.add_argument(
            f"--{name}-port",
            type=int,
            default=urlsplit(simulation.endpoints()[name]).port,
        )
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT)
    parser.add_argument("--host", default="standalone")
    results(asyncio.run(run(parser.parse_args())))
