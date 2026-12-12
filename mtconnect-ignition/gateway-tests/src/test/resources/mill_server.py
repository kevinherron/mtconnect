"""Independent MTConnect sources on one disposable container, controlled by Mill.java."""

import gzip
import json
import ssl
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Lock, Thread
from urllib.parse import parse_qs, unquote, urlsplit
from xml.etree import ElementTree as ET

from agent import COMPONENTS, ROOT, STEPS, Mill, timestamp

# The mill recording groups observations by component before we route them to devices.
COMPONENTS["aux"] = ("Device", "Loader")


class Machine(Mill):
    def __init__(self):
        self.requests = Counter()
        self.authorization = None
        self.reprobe = Event()
        self.inventory = Event()
        self.inventory.set()
        super().__init__()

    def change(self, state):
        super().change(state)
        if state == "ready":
            self.online = True
            self.fault = None
            self.startup = "consistent"
            self.revision = 0
            self.partial = False
            self.tool = ET.parse(ROOT / "tool.xml").getroot()
            self.add("mill", "Events", "AssetRemoved", "removed", "UNAVAILABLE")

    def position(self, value, axis="x"):
        self.step += 1
        self.add(axis, "Samples", "Position", axis + "pos", value, subType="ACTUAL")

    def condition(self, level, code, text):
        self.step += 1
        previous = self.current.copy()
        self.add(
            "x",
            "Condition",
            level,
            "system",
            text,
            type="SYSTEM",
            **({"nativeCode": code or ""} if code or level != "Normal" else {}),
        )
        if level == "Normal" and code:
            previous.pop(("system", code), None)
            if any(key == "system" for key, _ in previous):
                self.current = previous
        if level == "Unavailable":
            self.current = {k: v for k, v in self.current.items() if k[0] != "system"}
            self.current["system", None] = self.history[-1]

    def change_assets(self, action, minutes=None, parts=None):
        self.step += 1
        self.partial = action == "partial"
        if action == "tool":
            self.tool = ET.parse(ROOT / "tool.xml").getroot()
            self.tool.set("timestamp", timestamp(self.step))
            self.tool.find(".//ToolLife").text = str(minutes)
            items = ET.SubElement(
                self.tool.find("CuttingToolLifeCycle"), "CuttingItems", count="1"
            )
            insert = ET.SubElement(items, "CuttingItem", indices="1", itemId="insert-1")
            ET.SubElement(
                insert,
                "ItemLife",
                type="PART_COUNT",
                countDirection="UP",
                warning="120",
            ).text = str(parts)
        if action == "remove":
            self.tool = None
            tag, item = "AssetRemoved", "removed"
        else:
            tag, item = "AssetChanged", "tool"
        self.add("mill", "Events", tag, item, "EM-12", assetType="CuttingTool")

    def command(self, action, **args):
        if action in STEPS:
            self.change(action)
        elif action == "restart":
            self.change("ready")
        elif action in ("offline", "online"):
            self.online = action == "online"
        elif action in ("malformed-probe", "mismatched-current", "consistent"):
            self.startup = action
        elif action == "hold-assets":
            self.inventory.clear()
        elif action == "release-assets":
            self.inventory.set()
        elif action == "authorize":
            self.authorization = args["header"]
        elif action == "switch":
            self.step += 1
            self.revision += 1
            if self.revision % 2:
                self.add("aux", "Events", "Availability", "ready", "AVAILABLE")
            else:
                del self.current["ready", None]
        elif action == "position":
            self.position(**args)
        elif action == "inject":
            # Arm the fault and append a nonempty sample atomically. The first
            # value is lost on resync. The second must arrive via /current.
            self.fault = args["fault"]
            self.position("99.5")
            self.position(args["value"])
        elif action == "availability":
            self.step += 1
            self.add("mill", "Events", "Availability", "availability", args["value"])
        elif action == "points":
            self.step += 1
            self.series(args["value"])
        elif action == "condition":
            self.condition(**args)
        elif action in ("tool", "partial", "complete", "remove"):
            self.change_assets(action, **args)
        elif action != "state":
            raise ValueError(f"Unknown command {action}")
        return {
            "instance": self.instance,
            "nextSequence": len(self.history) + 1,
            "timestamp": timestamp(self.step),
            "requests": self.requests,
        }

    def request(self, operation, query):
        root = super().request(operation, query)
        header = root.find("Header")
        # Keep the full native history even for a 90-minute soak. The short mill
        # recording advertises just 1024 rows, which the busy peer soon exceeds.
        if "bufferSize" in header.attrib:
            header.set("bufferSize", "65536")
        header.set("deviceModelChangeTime", timestamp(self.revision))
        moved = self.revision % 2
        if operation in ("probe", "assets"):
            header.set("assetCount", "0" if self.tool is None else "1")
        if operation == "probe":
            ET.SubElement(
                root.find(".//DataItems"),
                "DataItem",
                id="removed",
                category="EVENT",
                type="ASSET_REMOVED",
            )
            if moved:
                # Move an entire axis and its readings to another device.
                axes = root.find(".//Axes/Components")
                y = axes.find("Linear[@id='y']")
                axes.remove(y)
                loader = ET.SubElement(
                    root.find("Devices"),
                    "Device",
                    name="Loader",
                    id="aux",
                    uuid="aux-01",
                )
                ET.SubElement(
                    ET.SubElement(loader, "DataItems"),
                    "DataItem",
                    id="ready",
                    category="EVENT",
                    type="AVAILABILITY",
                )
                ET.SubElement(loader, "Components").append(y)
        elif operation == "assets":
            assets = root.find("Assets")
            assets.clear()
            if self.tool is not None and not self.partial:
                assets.append(self.tool)
        elif moved and operation in ("current", "sample"):
            streams = [
                s
                for s in root.findall(".//ComponentStream")
                if s.get("componentId") in ("aux", "y")
            ]
            if streams:
                mill = root.find(".//DeviceStream")
                for stream in streams:
                    mill.remove(stream)
                if len(mill) == 0:
                    root.find("Streams").remove(mill)
                ET.SubElement(
                    root.find("Streams"), "DeviceStream", name="Loader", uuid="aux-01"
                ).extend(streams)
        return root

    def response(self, operation, query, authorization):
        self.requests[operation] += 1
        if self.authorization:
            if authorization != self.authorization:
                self.requests["unauthorized"] += 1
                return 401, b"", None
            self.requests["authorized"] += 1
        if not self.online:
            return 503, b"", None
        if operation == "probe":
            self.reprobe.set()
            if self.startup == "malformed-probe":
                return 200, b"<MTConnectDevices><Header", None
        fault = self.fault if operation == "sample" else None
        if fault:
            self.fault = None
            self.requests[fault] += 1
            self.reprobe.clear()
        root = self.request(operation, query)
        if operation == "current" and self.startup == "mismatched-current":
            root.find("Header").set("instanceId", str(self.instance + 1))
        if fault in ("gap", "overrun"):
            samples = root.find(".//Samples")
            samples.remove(samples[0])
            if fault == "overrun":
                root.find("Header").set("firstSequence", samples[0].get("sequence"))
        body = ET.tostring(root, encoding="utf-8")
        if fault == "malformed":
            body = b"<MTConnectStreams><Header"
        elif fault == "oversized":
            # Small on the wire, valid XML over the decoded document limit.
            body = gzip.compress(b" " * 65536 + body)
        return 200, body, fault


machines = {}
lock = Lock()


class Handler(BaseHTTPRequestHandler):
    # Reuse connections under sustained polling. In particular a second, non-idempotent
    # control POST must never race the server closing the preceding response.
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def do_POST(self):
        name = unquote(self.path.strip("/"))
        if self.headers.get("X-Fixture") != "mill":
            self.send_error(404)
            return
        try:
            command = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            with lock:
                if command["action"] == "create":
                    machines[name] = Machine()
                    command["action"] = "state"
                body = json.dumps(machines[name].command(**command)).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (KeyError, ValueError) as error:
            self.send_error(400, str(error))

    def do_GET(self):
        if self.path == "/health":
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        url = urlsplit(self.path)
        name, _, operation = url.path.strip("/").partition("/")
        with lock:
            machine = machines.get(unquote(name))
            if machine is None:
                self.send_error(404)
                return
            status, body, fault = machine.response(
                operation, parse_qs(url.query), self.headers.get("Authorization")
            )
        # Hold a single request until the client gives up and starts recovery.
        # The control API, asset worker and other agents must keep responding.
        try:
            if operation == "assets":
                # Hold the already serialized inventory, even across outages.
                machine.inventory.wait(60)
            if fault == "headers":
                machine.reprobe.wait(10)
            self.send_response(status)
            self.send_header("Content-Type", "application/xml")
            if fault == "oversized":
                self.send_header("Content-Encoding", "gzip")
            if fault == "truncated":
                self.send_header("Connection", "close")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if fault == "body":
                machine.reprobe.wait(10)
            self.wfile.write(body[: len(body) // 2] if fault == "truncated" else body)
        except (BrokenPipeError, ConnectionResetError):
            pass  # A timed-out client has already closed this connection.

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain("/mill.crt", "/mill.key")
    with (
        ThreadingHTTPServer(("", 5443), Handler) as https,
        ThreadingHTTPServer(("", 5000), Handler) as http,
    ):
        https.socket = context.wrap_socket(https.socket, server_side=True)
        Thread(target=https.serve_forever, daemon=True).start()
        http.serve_forever()
