"""Loopback fault source. Controls are Python methods, never exposed over HTTP."""

import sys
from contextlib import contextmanager
from copy import deepcopy
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from threading import RLock, Thread
from urllib.parse import parse_qs, urlsplit
from xml.etree import ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from mill.agent import Mill, timestamp

from edge_cases import add_declarations

TOOLS = (
    Path(__file__).resolve().parents[2]
    / "mtconnect-client/src/test/resources/MTConnectAssets_2.0.xml"
)


class Machine(Mill):
    """Extend the demonstration mill without modifying its recording or its HTTP API."""

    def __init__(self, online=True):
        self.lock = RLock()
        self.online = online
        self.fault = None
        self.probes = 0
        self.revision = 0
        self.asset = "EM-12"
        self.mazak = ET.parse(TOOLS).find(
            "{*}Assets/{*}CuttingTool[@assetId='M8015P520ZN1.77']"
        )
        super().__init__()
        self.add("mill", "Events", "Block", "block", "G00")
        self.add("mill", "Samples", "Orientation", "head", "1.5 -2.5 3")
        self.add("mill", "Events", "Rotation", "frame", "0 0 90")
        self.add("mill", "Samples", "Length", "stock", "50", subType="USEABLE")
        self.add(
            "x",
            "Samples",
            "TemperatureTimeSeries",
            "variable",
            "2 3",
            sampleRate="25",
            sampleCount="2",
        )

    def push(self, *args, **attributes):
        with self.lock:
            self.step += 1
            self.add(*args, **attributes)
            return self.history[-1][-1]

    def condition(self, tag, code, text, **attributes):
        with self.lock:
            previous = self.current.copy()
            xml = self.push(
                "x",
                "Condition",
                tag,
                "system",
                text,
                type="SYSTEM",
                nativeCode=code,
                **attributes,
            )
            if tag == "Normal" and code:
                previous.pop(("system", code), None)
                if any(key == "system" for key, _ in previous):
                    self.current = previous
            if tag == "Unavailable":
                self.current = {
                    k: v for k, v in self.current.items() if k[0] != "system"
                }
                self.current["system", None] = self.history[-1]
            return xml

    def switch(self):
        with self.lock:
            self.revision += 1
            if self.revision % 2:
                self.push("mill", "Events", "ControllerMode", "execution", "AUTOMATIC")
            else:
                self.push("mill", "Events", "Execution", "execution", "ACTIVE")

    def model(self, devices):
        device = devices[0]
        items = device.find("DataItems")
        ET.SubElement(
            items,
            "DataItem",
            id="block",
            category="EVENT",
            type="BLOCK",
            discrete="true",
        )
        # 1.4 Part 2 spells this USEABLE. The 1.4 XSD omits it.
        ET.SubElement(
            items,
            "DataItem",
            id="stock",
            category="SAMPLE",
            type="LENGTH",
            subType="USEABLE",
            units="MILLIMETER",
        )
        ET.SubElement(
            items,
            "DataItem",
            id="jog",
            category="EVENT",
            type="PATH_FEEDRATE_OVERRIDE",
            subType="JOG",
            units="PERCENT",
        )
        x = device.find(".//Linear[@id='x']/DataItems")
        ET.SubElement(
            x,
            "DataItem",
            id="variable",
            category="SAMPLE",
            type="TEMPERATURE",
            units="CELSIUS",
            representation="TIME_SERIES",
        )
        ET.SubElement(
            x,
            "DataItem",
            id="vector",
            category="SAMPLE",
            type="PATH_POSITION",
            units="MILLIMETER_3D",
            representation="TIME_SERIES",
        )
        add_declarations(device)
        if self.revision % 2:
            device.find(".//DataItem[@id='execution']").set("type", "CONTROLLER_MODE")
            device.find(".//DataItem[@id='temp']").set("significantDigits", "6")
            axes = device.find(".//Axes/Components")
            axes.remove(axes.find("Linear[@id='y']"))
            axes.append(
                ET.fromstring("""<Linear id="z" name="Z"><DataItems>
                <DataItem id="zpos" category="SAMPLE" type="POSITION" units="MILLIMETER"/>
                </DataItems></Linear>""")
            )
            devices.append(
                ET.fromstring("""<Device id="aux" uuid="aux-01" name="Loader"><DataItems>
                <DataItem id="ready" category="EVENT" type="AVAILABILITY"/>
                </DataItems></Device>""")
            )

    def request(self, operation, query):
        root = super().request(operation, query)
        header = root.find("Header")
        header.set("deviceModelChangeTime", timestamp(self.revision))
        if operation in ("", "probe", "assets"):
            header.set("assetCount", "2")
        if operation in ("", "probe"):
            self.probes += 1
            self.model(root.find("Devices"))
        elif operation == "assets":
            root.find(".//CuttingTool").set("assetId", self.asset)
            # Keep the recorded UUID to exercise an asset without a probed device.
            root.find("Assets").append(self.mazak)
        elif operation in ("sample", "current"):
            if self.revision % 2:
                for stream in root.findall(".//DeviceStream"):
                    y = stream.find("ComponentStream[@componentId='y']")
                    if y is not None:
                        stream.remove(y)
            if operation == "sample" and self.fault:
                if self.fault == "overrun":
                    header.set("firstSequence", str(int(query["from"][0]) + 1))
                elif self.fault == "gap":
                    root = deepcopy(root)
                    obs = root.find(".//*[@sequence]")
                    if obs is None:
                        return root
                    obs.set("sequence", str(int(obs.get("sequence")) + 1))
                self.fault = None
        return root


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        url = urlsplit(self.path)
        machine = self.server.machine
        with machine.lock:
            if not machine.online:
                self.send_error(503)
                return
            op = url.path.strip("/")
            if machine.fault == "malformed" and op == "sample":
                machine.fault = None
                data = b"<MTConnectStreams><Header"
            else:
                data = ET.tostring(
                    machine.request(op, parse_qs(url.query)), encoding="utf-8"
                )
        self.send_response(200)
        self.send_header("Content-Type", "application/xml")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


@contextmanager
def source(online=True):
    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        server.machine = Machine(online)
        server.machine.url = f"http://127.0.0.1:{server.server_port}"
        worker = Thread(target=server.serve_forever, args=(0.05,), daemon=True)
        worker.start()
        try:
            yield server.machine
        finally:
            server.shutdown()
            worker.join()
