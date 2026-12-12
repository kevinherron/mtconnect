"""Generate XML, operate the simulated sources, or serve SHDR inside Compose."""

import argparse
import asyncio
import json
import os
import socket
import time
from datetime import UTC, datetime
from pathlib import Path
from xml.etree import ElementTree as ET

from machines import STATIONS, VENDORS, Machine

TARGET = Path(
    os.getenv("MTC_STATION_DIR") or Path(__file__).resolve().parent / "target"
)
ADAPTER_PORT = int(os.getenv("MTC_ADAPTER_PORT", "7878"))
CONTROL_PORT = int(os.getenv("MTC_CONTROL_PORT", "26509"))


def endpoints():
    return {
        name: "http://127.0.0.1:"
        + os.getenv(f"MTC_{name.upper()}_PORT", str(26500 + s.offset))
        for name, s in STATIONS.items()
    }


def generate(directory=TARGET):
    for name, station in STATIONS.items():
        model = Machine(name)
        out = directory / name
        out.mkdir(parents=True, exist_ok=True)
        ET.indent(model.document)
        ET.ElementTree(model.document).write(
            out / "Devices.xml", encoding="utf-8", xml_declaration=True
        )
        config = f"""Devices = /mtconnect/config/Devices.xml
SchemaVersion = {station.version}
Port = 5000
BufferSize = {9 if name == "behavior" else 12}
ReconnectInterval = 1000
DisableAgentDevice = {"false" if name == "v18" else "true"}
EnableSourceDeviceModels = {"true" if name == "behavior" else "false"}
Adapters {{
  {station.name} {{
    Host = adapter
    Port = {ADAPTER_PORT + station.offset}
    FilterDuplicates = false
  }}
}}
logger_config {{
  output = cout
  level = warn
}}
"""
        if name == "modern":
            for section in ("DevicesNamespaces", "StreamsNamespaces"):
                config += section + " {\n"
                for prefix, uri in VENDORS.items():
                    config += f"  {prefix} {{\n    Urn = {uri}\n  }}\n"
                config += "}\n"
        (out / "agent.cfg").write_text(config)


def enum_steps(agent="reference"):
    """Each ordinal advances the labels in parallel, never mixing incompatible subtypes."""
    choices = Machine(agent).choices
    for ordinal in range(max(map(len, choices.values()))):
        yield (
            ordinal,
            {
                key: labels[ordinal]
                for key, labels in choices.items()
                if ordinal < len(labels)
            },
        )


def tool(life=86, asset="EM-12"):
    return (
        f'@ASSET@|{asset}|CuttingTool|<CuttingTool assetId="{asset}" toolId="12" serialNumber="4812">'
        "<CuttingToolLifeCycle><CutterStatus><Status>AVAILABLE</Status></CutterStatus>"
        f'<ToolLife type="MINUTES" countDirection="DOWN" initial="120" limit="10">{life}</ToolLife>'
        "</CuttingToolLifeCycle></CuttingTool>"
    )


SCENARIOS = {
    "warning": ["hw|WARNING|P01|1|HIGH|Voltage high"],
    "fault": ["hw|FAULT|F02|2|LOW|Supply failure"],
    "escalate": ["hw|FAULT|P01|3|HIGH|Overvoltage"],
    "clear": ["hw|NORMAL|P01|||Voltage restored"],
    "normal": ["hw|NORMAL||||"],
    "unavailable": ["hw|UNAVAILABLE|C03|4|LOW|Sensor disconnected"],
    "offline": ["avail|UNAVAILABLE", "voltage|UNAVAILABLE"],
    "bounds": ["voltage|-48", "voltage|0", "voltage|48"],
    "counter": ["count|0:SHIFT"],
    "message": ["note|P01|Coded message"],
    "repeat": ["block|G01 X1", "current|3|100|2.0 2.1 2.2"],
    "rate": ["current|3|50|3.0 3.1 3.2"],
    "asset": [tool()],
    "modify": [tool(72)],
    "remove": ["@REMOVE_ASSET@|EM-12"],
    "retool": ["@REMOVE_ASSET@|EM-12", tool(120, "EM-13")],
    "material": [
        '@ASSET@|RM-1|RawMaterial|<RawMaterial assetId="RM-1"><Form>BAR</Form></RawMaterial>'
    ],
    "patch": ["vars|feed=3 station", "offsets|G54={X=7 Y=0} G55"],
    "overrun": [f"count|{n}" for n in range(1000, 3000)],
}


def frames(agent, action):
    if action == "reset":
        values = Machine(agent).values
    elif action.startswith("enum"):
        values = dict(enum_steps(agent))[int(action[4:])]
    elif action in ("replace", "restore") and agent == "behavior":
        model = Machine(agent, replacement=action == "replace")
        xml = ET.tostring(model.device, encoding="unicode")
        return [f"* deviceModel: --multiline--MODEL\n{xml}\n--multiline--MODEL"]
    else:
        return SCENARIOS[action]
    return [f"{key}|{value}" for key, value in values.items()]


class Adapter:
    def __init__(self, name):
        self.name = name
        self.statistics = {
            item.get("id")
            for item in Machine(name).document.findall(".//DataItem[@statistic]")
        }
        self.connected = asyncio.Event()
        self.enabled = True
        self.writer = None

    async def accept(self, reader, writer):
        if not self.enabled:
            writer.close()
            return
        self.writer = writer
        self.connected.set()
        print(self.name, "connected")
        try:
            await self.emit(frames(self.name, "reset"))
            while line := await reader.readline():
                if line.startswith(b"* PING"):
                    writer.write(b"* PONG 1000\n")
                    await writer.drain()
        except ConnectionError:
            pass
        finally:
            writer.close()
            if writer is self.writer:
                self.connected.clear()
                self.writer = None
            print(self.name, "disconnected")

    async def emit(self, rows):
        await asyncio.wait_for(self.connected.wait(), 10)
        stamp = datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
        for row in rows:
            # Part 2 §7.2.2.4 requires a duration for every statistic.
            duration = "@1.5" if row.partition("|")[0] in self.statistics else ""
            prefix = "" if row.startswith("* ") else stamp + duration + "|"
            self.writer.write(f"{prefix}{row}\n".encode())
        await self.writer.drain()
        return stamp

    async def apply(self, command):
        action = command.get("action")
        if action == "disconnect":
            self.enabled = False
            if self.writer:
                self.writer.close()
                self.connected.clear()
            return
        if action == "reconnect":
            self.enabled = True
            await asyncio.wait_for(self.connected.wait(), 10)
            return
        rows = [command["row"]] if "row" in command else frames(self.name, action)
        return await self.emit(rows)


async def serve():
    sources = {name: Adapter(name) for name in STATIONS}

    async def control(reader, writer):
        try:
            command = json.loads(await asyncio.wait_for(reader.readline(), 3))
            result = {"timestamp": await sources[command["agent"]].apply(command)}
        except (KeyError, ValueError, TypeError, OSError, AttributeError) as error:
            result = {"error": repr(error)}
        writer.write((json.dumps(result) + "\n").encode())
        await writer.drain()
        writer.close()

    sockets = [
        await asyncio.start_server(
            adapter.accept, "0.0.0.0", ADAPTER_PORT + STATIONS[name].offset
        )
        for name, adapter in sources.items()
    ]
    sockets.append(await asyncio.start_server(control, "0.0.0.0", 8000))
    await asyncio.gather(*(server.serve_forever() for server in sockets))


def command(agent, **payload):
    if agent not in STATIONS:
        raise ValueError(agent)
    with socket.create_connection(
        ("127.0.0.1", CONTROL_PORT), timeout=15
    ) as connection:
        connection.sendall((json.dumps({"agent": agent, **payload}) + "\n").encode())
        with connection.makefile("rb") as stream:
            result = json.loads(stream.readline())
    if "error" in result:
        raise RuntimeError(f"{agent}: {result['error']}")
    return result["timestamp"]


def step(agent, action):
    return command(agent, action=action)


def send(agent, row):
    return command(agent, row=row)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="op", required=True)
    sub.add_parser("generate")
    sub.add_parser("serve")
    for operation in ("step", "send", "cycle"):
        p = sub.add_parser(operation)
        p.add_argument("agent", choices=STATIONS)
        if operation != "cycle":
            p.add_argument(
                "action",
                help="SHDR payload"
                if operation == "send"
                else f"reset, enumN, disconnect, reconnect, replace, restore, {', '.join(SCENARIOS)}",
            )
        else:
            p.add_argument("--interval", type=float, default=2)
    args = parser.parse_args()
    if args.op == "generate":
        generate()
    elif args.op == "serve":
        asyncio.run(serve())
    elif args.op == "cycle":
        try:
            while True:
                for action in ("warning", "fault", "clear", "normal", "rate", "reset"):
                    print(action, step(args.agent, action), flush=True)
                    time.sleep(args.interval)
        except KeyboardInterrupt:
            step(args.agent, "reset")
    elif args.op == "send":
        print(send(args.agent, args.action))
    else:
        print(step(args.agent, args.action))


if __name__ == "__main__":
    main()
