"""A deterministic, loopback MTConnect 2.0 source for demonstrations. Python 3.11+."""

import argparse
import json
from datetime import UTC, datetime, timedelta
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from urllib.request import Request, urlopen
from xml.etree import ElementTree as ET

HOST, PORT = "127.0.0.1", 15003
START = datetime(2026, 12, 11, 18, tzinfo=UTC)
ROOT = Path(__file__).parent
COMPONENTS = {"mill": ("Device", "Mill"), "x": ("Linear", "X"), "y": ("Linear", "Y")}
STEPS = ("ready", "warning", "fault", "clear", "reset", "series")


def timestamp(step):
    return (
        (START + timedelta(seconds=step))
        .isoformat(timespec="milliseconds")
        .replace("+00:00", "Z")
    )


class Mill:
    """Each command appends a known batch. A new take starts a new agent instance."""

    def __init__(self):
        self.instance = int(START.timestamp()) - 1
        self.change("ready")

    def change(self, state):
        step = STEPS.index(state)
        if step and step != self.step + 1:
            raise ValueError("Run steps in order: " + ", ".join(STEPS))
        self.step = step

        if state == "ready":
            self.instance += 1
            self.history = []
            self.current = {}
            self.add("mill", "Samples", "PathPosition", "path", "125.25 -48.5 12.75")
            self.add("mill", "Events", "Availability", "availability", "AVAILABLE")
            self.add("mill", "Events", "Execution", "execution", "ACTIVE")
            self.add("mill", "Events", "PartCount", "count", "148")
            self.add("mill", "Events", "Message", "message", "Lot 42 in progress")
            self.add(
                "mill",
                "Events",
                "AssetChanged",
                "tool",
                "EM-12",
                assetType="CuttingTool",
            )
            self.add("x", "Samples", "Position", "xpos", "125.25", subType="ACTUAL")
            self.add(
                "x", "Samples", "Temperature", "temp", "42.75", compositionId="motor"
            )
            self.series("42.25 42.5 42.75")
            self.add("x", "Condition", "Normal", "system", "Ready", type="SYSTEM")
            self.add("y", "Samples", "Position", "ypos", "-48.5", subType="ACTUAL")
        elif state == "warning":
            self.add(
                "x",
                "Condition",
                "Warning",
                "system",
                "Motor temperature rising",
                type="SYSTEM",
                nativeCode="T01",
                qualifier="HIGH",
            )
        elif state == "fault":
            self.add(
                "x",
                "Condition",
                "Fault",
                "system",
                "Cooling fan stopped",
                type="SYSTEM",
                nativeCode="F02",
            )
            self.add("mill", "Events", "Message", "message", "Inspect X axis fan")
        elif state == "clear":
            # One codeless Normal ends both independent activations.
            self.add(
                "x", "Condition", "Normal", "system", "Cooling restored", type="SYSTEM"
            )
        elif state == "reset":
            self.add(
                "mill", "Events", "PartCount", "count", "0", resetTriggered="SHIFT"
            )
        elif state == "series":
            self.series("43 43.25 43.5")

    def series(self, text):
        self.add(
            "x",
            "Samples",
            "TemperatureTimeSeries",
            "series",
            text,
            statistic="AVERAGE",
            sampleRate="100",
            sampleCount="3",
            duration="0.03",
        )

    def add(self, component, category, tag, item, value, **attributes):
        element = ET.Element(
            tag,
            dataItemId=item,
            sequence=str(len(self.history) + 1),
            timestamp=timestamp(self.step),
            **attributes,
        )
        element.text = value
        row = (component, category, element)
        self.history.append(row)
        code = None
        if category == "Condition":
            if tag == "Normal":
                self.current = {
                    key: row for key, row in self.current.items() if key[0] != item
                }
            else:
                self.current.pop((item, None), None)
                code = attributes["nativeCode"]
        self.current[item, code] = row

    def document(self, family, **header):
        root = ET.Element(
            "MTConnect" + family, xmlns=f"urn:mtconnect.org:MTConnect{family}:2.0"
        )
        if family == "Error":
            header["bufferSize"] = 1024
        else:
            header["deviceModelChangeTime"] = timestamp(0)
        ET.SubElement(
            root,
            "Header",
            creationTime=timestamp(self.step),
            sender="fixture",
            instanceId=str(self.instance),
            version="2.0.0.0",
            **{key: str(value) for key, value in header.items()},
        )
        return root, ET.SubElement(root, family if family != "Error" else "Errors")

    def request(self, operation, query):
        if operation in ("", "probe"):
            root, devices = self.document(
                "Devices", bufferSize=1024, assetBufferSize=8, assetCount=1
            )
            devices.append(ET.parse(ROOT / "mill.xml").getroot())
        elif operation in ("asset", "assets", "asset/EM-12", "assets/EM-12"):
            root, assets = self.document("Assets", assetBufferSize=8, assetCount=1)
            assets.append(ET.parse(ROOT / "tool.xml").getroot())
        elif operation in ("current", "sample"):
            return self.streams(operation, query)
        else:
            root, errors = self.document("Error")
            ET.SubElement(
                errors, "Error", errorCode="UNSUPPORTED"
            ).text = "Unsupported operation"
        return root

    def streams(self, operation, query):
        last = len(self.history)
        if operation == "current":
            rows = list(self.current.values())
            cursor = last + 1
        else:
            start = int(query.get("from", ["1"])[0])
            count = int(query.get("count", ["100"])[0])
            if not 1 <= start <= last + 1 or count < 1:
                root, errors = self.document("Error")
                ET.SubElement(
                    errors, "Error", errorCode="OUT_OF_RANGE"
                ).text = "Invalid sample range"
                return root
            rows = self.history[start - 1 : start - 1 + count]
            cursor = start + len(rows)

        root, streams = self.document(
            "Streams",
            bufferSize=1024,
            firstSequence=1,
            lastSequence=last,
            nextSequence=cursor,
        )
        if rows:
            device = ET.SubElement(streams, "DeviceStream", name="Mill", uuid="mill-01")
            for key, (kind, name) in COMPONENTS.items():
                selected = [
                    (group, item) for owner, group, item in rows if owner == key
                ]
                if not selected:
                    continue
                component = ET.SubElement(
                    device,
                    "ComponentStream",
                    componentId=key,
                    component=kind,
                    name=name,
                )
                for group in ("Samples", "Events", "Condition"):
                    items = [item for tag, item in selected if tag == group]
                    if items:
                        ET.SubElement(component, group).extend(items)
        return root


class Handler(BaseHTTPRequestHandler):
    def send(self, payload, media_type):
        self.send_response(200)
        self.send_header("Content-Type", media_type)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def state(self):
        agent = self.server.agent
        body = {
            "state": STEPS[agent.step],
            "instanceId": agent.instance,
            "lastSequence": len(agent.history),
        }
        self.send(json.dumps(body).encode(), "application/json")

    def do_GET(self):
        url = urlsplit(self.path)
        if url.path == "/state":
            self.state()
            return
        try:
            root = self.server.agent.request(url.path.strip("/"), parse_qs(url.query))
        except ValueError as error:
            self.send_error(400, str(error))
            return
        ET.indent(root)
        self.send(
            ET.tostring(root, encoding="utf-8", xml_declaration=True), "application/xml"
        )

    def do_POST(self):
        if (
            not self.path.startswith("/state/")
            or self.headers.get("X-Fixture") != "mill"
        ):
            self.send_error(404)
            return
        try:
            self.server.agent.change(self.path.removeprefix("/state/"))
        except ValueError as error:
            self.send_error(409, str(error))
            return
        self.state()

    def log_message(self, format, *args):
        if self.command == "POST":
            super().log_message(format, *args)


def command(step):
    request = Request(
        f"http://{HOST}:{PORT}/state/{step}",
        method="POST",
        headers={"X-Fixture": "mill"},
    )
    with urlopen(request, timeout=5) as response:
        return json.load(response)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("serve", *STEPS))
    action = parser.parse_args().action
    if action == "serve":
        with HTTPServer((HOST, PORT), Handler) as server:
            server.agent = Mill()
            print(f"MTConnect fixture at http://{HOST}:{PORT}/probe", flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
    else:
        print(command(action))
