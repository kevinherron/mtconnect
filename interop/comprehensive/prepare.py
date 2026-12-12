# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Set the local comprehensive simulation to the held snapshot for verify.py."""

import argparse
import asyncio
from xml.etree import ElementTree as ET

from asyncua import Client

import catalog
import simulation
from enum_sweep import snapshot
from expectations import Vocabulary
from verify import DEFAULT_ENDPOINT, download, synchronized
from wire import Wire


def tool_life(assets):
    path = (
        "{*}Assets/{*}CuttingTool[@assetId='EM-12']/{*}CuttingToolLifeCycle/{*}ToolLife"
    )
    value = assets.findtext(path)
    return float(value) if value else None


async def inventory(url, life, stock):
    deadline = asyncio.get_running_loop().time() + 15
    while True:
        raw = await asyncio.to_thread(download, url, "assets")
        assets = ET.fromstring(raw)
        material = assets.find("{*}Assets/{*}RawMaterial[@assetId='RM-1']")
        if tool_life(assets) == life and (not stock or material is not None):
            return {
                a.attrib["assetId"]: a.attrib["hash"] for a in assets.find("{*}Assets")
            }
        if asyncio.get_running_loop().time() >= deadline:
            raise TimeoutError(
                f"Expected tool life {life}, stock={stock}. Last /assets {raw[:2000]!r}"
            )
        await asyncio.sleep(0.05)


async def prepare(client):
    addresses = simulation.endpoints()
    w = Wire(client, await client.get_namespace_array(), Vocabulary(catalog.build()))
    for name in ("reference", "modern"):
        url = addresses[name]
        await asyncio.to_thread(simulation.step, name, "reset")
        current, _, _ = await snapshot(url, dict(simulation.enum_steps(name))[0])
        header = current.find("{*}Header")
        await synchronized(
            w, name, int(header.get("instanceId")), int(header.get("nextSequence"))
        )

    # Repeated runs on the same volume must also produce meaningful change
    # and removal events. Keep both the stock and replacement tool browsable.
    url = addresses["modern"]
    for action, life in (
        ("asset", 86),
        ("material", 86),
        ("modify", 72),
        ("remove", None),
        ("asset", 86),
        ("modify", 72),
    ):
        await asyncio.to_thread(simulation.step, "modern", action)
        hashes = await inventory(url, life, action != "asset")

    current, _, _ = await snapshot(
        url, {"machine_asset_chg": "EM-12", "machine_asset_rem": "EM-12"}
    )
    header = current.find("{*}Header")
    await synchronized(
        w, "modern", int(header.get("instanceId")), int(header.get("nextSequence"))
    )
    # Asset refresh is a separate worker. Wait for its own completion.
    deadline = asyncio.get_running_loop().time() + 20
    paths = {
        key: w.instance(f"agent/modern/asset/{key}/property/Hash") for key in hashes
    }
    while True:
        await w.read((node, "Value") for node in paths.values())
        actual = {key: w.value(node) for key, node in paths.items()}
        if actual == hashes:
            return
        if asyncio.get_running_loop().time() >= deadline:
            raise TimeoutError(f"Asset refresh expected {hashes}, got {actual}")
        await asyncio.sleep(0.1)


async def run(endpoint):
    async with Client(endpoint) as client:
        await prepare(client)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT)
    asyncio.run(run(parser.parse_args().endpoint))
