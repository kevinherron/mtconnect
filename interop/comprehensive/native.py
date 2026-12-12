"""Check generated inputs, native HTTP responses, XSD compatibility and the Java client."""

import argparse
import json
import os
import shutil
import subprocess
import tempfile
import time
from collections import Counter
from datetime import UTC, datetime
from hashlib import sha256
from http.client import parse_headers
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import urlopen
from xml.etree import ElementTree as ET

import simulation
from machines import STATIONS, VENDORS

HERE = Path(__file__).resolve().parent
DEFAULT_SCHEMAS = (
    Path.home() / "Documents/MTConnect OPC UA/Native MTConnect/XML schemas"
)
LIMIT = 4 * 1024 * 1024
# Only a matching issue on a particular response may be classified as known.
# New diagnostics still cause a failing exit even alongside a known issue.
ISSUES = [
    (
        "1.4",
        "probe",
        "}Components': This element is not expected.",
        "cppagent emits References before Components. The 1.4 Devices sequence requires the opposite.",
    ),
    (
        "1.4",
        "probe",
        "}CalibrationDate': This element is not expected.",
        "cppagent reorders SensorConfiguration. FirmwareVersion must come first in the 1.4 XSD.",
    ),
    (
        "1.4",
        "current",
        "}Mass': This element is not expected.",
        "1.4 Part 3 defines MASS. The compatibility XSD lacks the Mass observation element.",
    ),
    *[
        (
            "1.4",
            "current",
            f"}}AxisInterlock': [facet 'enumeration'] The value '{value}'",
            "1.4 Part 3 specifies ACTIVE/INACTIVE. The compatibility XSD uses YES/NO.",
        )
        for value in ("ACTIVE", "INACTIVE")
    ],
    (
        "1.8",
        "error",
        "}Header', attribute 'deviceModelChangeTime': The attribute 'deviceModelChangeTime' is not allowed.",
        "cppagent includes model change time on a 1.8 error, absent from that schema.",
    ),
    (
        "2.7",
        "error",
        "}OutOfRange', attribute 'errorCode': The attribute 'errorCode' is not allowed.",
        "cppagent emits the legacy attribute as well as a new typed error.",
    ),
    *[
        (
            "2.7",
            subject,
            "}Message', attribute 'nativeCode': The attribute 'nativeCode' is not allowed.",
            "SHDR carries a code. MessageType in the 2.7 XSD extends StringEventType without nativeCode.",
        )
        for subject in ("message", "sample", "multipart-1", "multipart-2")
    ],
    *[
        (
            "2.7",
            "assets",
            f"}}{kind}', attribute 'hash': The attribute 'hash' is not allowed.",
            "cppagent emits hashes since 2.2. The collected 2.7 asset declaration rejects hash.",
        )
        for kind in ("RawMaterial", "CuttingTool")
    ],
]


def known_issue(version, subject, diagnostic):
    if subject == "series" and "}AmperageTimeSeries'" in diagnostic:
        if "The attribute 'sampleCount' is required but missing." in diagnostic:
            return (
                "cppagent's initial UNAVAILABLE series omits the required sampleCount."
            )
        if "'UNAVAILABLE' is not a valid value of the local " in diagnostic:
            return "The XSD numeric list excludes the unavailable sentinel."
    for schema, operation, fragment, cause in ISSUES:
        if schema == version and subject == operation and fragment in diagnostic:
            return cause
    return None


def read_response(url):
    try:
        response = urlopen(url, timeout=8)
    except HTTPError as error:
        response = error
    with response:
        body = response.read(LIMIT + 1)
        if len(body) > LIMIT:
            raise ValueError(f"Response too large: {url}")
        return response.status, body


def multipart(url):
    """Read two actual response parts using the advertised boundary and byte counts."""
    with urlopen(url, timeout=8) as response:
        if response.headers.get_content_type() != "multipart/mixed":
            raise ValueError(f"Unexpected stream: {response.headers!s}")
        boundary = b"--" + response.headers.get_boundary().encode("ascii")
        for _ in range(2):
            line = response.readline(2048)
            if not line.strip():
                line = response.readline(2048)
            if line.strip() != boundary:
                raise ValueError(f"Expected {boundary!r}, got {line!r}")
            headers = parse_headers(response)
            size = int(headers["Content-Length"])
            if not 0 < size <= LIMIT or headers.get_content_type() != "application/xml":
                raise ValueError(f"Invalid XML part: {headers!s}")
            body = response.read(size)
            if len(body) != size:
                raise EOFError("Truncated XML part")
            yield body


def vendor_schema(directory, base):
    """Declare our own substitution-group members without editing the native schema."""
    stream = "urn:mtconnect.org:MTConnectStreams:2.7"
    imports = [f'<xs:import namespace="{stream}" schemaLocation="{base.name}"/>']
    for prefix, names in {
        "cl": ["ReservoirVolume", "Temperature"],
        "op": ["PulseEnergy", "Temperature"],
    }.items():
        uri = VENDORS[prefix]
        fields = "".join(
            f'<xs:element name="{name}" type="m:CommonSampleType" substitutionGroup="m:CommonSample"/>'
            for name in names
        )
        if prefix == "op":
            fields += '<xs:element name="Execution" type="m:StringEventType" substitutionGroup="m:StringEvent"/>'
        schema = directory / f"{prefix}.xsd"
        schema.write_text(
            f'<xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:m="{stream}" '
            f'targetNamespace="{uri}">{imports[0]}{fields}</xs:schema>'
        )
        imports.append(f'<xs:import namespace="{uri}" schemaLocation="{schema.name}"/>')
    bundle = directory / "extended.xsd"
    bundle.write_text(
        '<xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">'
        + "".join(imports)
        + "</xs:schema>"
    )
    return bundle


def sequence(root):
    return sorted(
        int(obs.attrib["sequence"]) for obs in root.iter() if "dataItemId" in obs.attrib
    )


class Audit:
    def __init__(self, output, schemas):
        self.output = output
        self.schemas = schemas
        self.checks = []
        self.hashes = {}
        self.versions = {}
        (output / "native").mkdir(parents=True, exist_ok=True)

    def check(self, subject, check, expected, actual, *, status=None, **extra):
        path = f"native/{self.agent}-{subject}.xml"
        if (self.output / path).exists():
            extra["file"] = path
        self.checks.append(
            dict(
                agent=self.agent,
                version=self.version,
                subject=subject,
                check=check,
                expected=expected,
                actual=actual,
                status=status or ("pass" if actual == expected else "fail"),
                **extra,
            )
        )

    def validate(self, subject, kind, body):
        if self.schemas is None or self.version == "2.8":
            why = (
                "Disabled explicitly"
                if self.schemas is None
                else "2.8 XMI available, no corresponding collected XSD"
            )
            self.check(subject, "XSD", "valid", None, status="skip", note=why)
            return
        name = f"MTConnect{kind}_{self.version}_1.0.xsd"
        schema = self.schemas / self.version / name
        self.hashes[name] = sha256(schema.read_bytes()).hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            shutil.copy(self.schemas / "Common/xlink.xsd", directory)
            base = Path(shutil.copy(schema, directory))
            if self.agent == "modern" and kind == "Streams":
                base = vendor_schema(directory, base)
            result = subprocess.run(
                ["xmllint", "--nonet", "--noout", "--schema", base, "-"],
                input=body,
                check=False,
                capture_output=True,
                timeout=10,
                env={**os.environ, "LC_ALL": "C"},
            )
        if result.returncode == 0:
            self.check(subject, "XSD", "valid", "valid", schema=name)
            return
        errors = {
            line.split("Schemas validity error : ", 1)[1]
            for line in result.stderr.decode().splitlines()
            if "Schemas validity error : " in line
        }
        if not errors or result.returncode != 3:
            raise RuntimeError(result.stderr.decode())
        for message in sorted(errors):
            cause = known_issue(self.version, subject, message)
            self.check(
                subject,
                "XSD",
                "valid",
                message,
                status="known" if cause else "fail",
                schema=name,
                note=cause,
            )

    def document(self, subject, kind, body):
        (self.output / "native" / f"{self.agent}-{subject}.xml").write_bytes(body)
        root = ET.fromstring(body)
        expected = (
            f"{{urn:mtconnect.org:MTConnect{kind}:{self.version}}}MTConnect{kind}"
        )
        self.check(subject, "Root QName", expected, root.tag)
        self.validate(subject, kind, body)
        return root

    def fetch(self, subject, kind, path, status=200):
        code, body = read_response(f"{self.base}/{path}")
        root = self.document(subject, kind, body)
        self.check(subject, "HTTP status", status, code, request=path)
        return root

    def window(self, subject, root, start, count):
        self.check(
            subject,
            "Contiguous range",
            list(range(start, start + count)),
            sequence(root),
        )
        self.check(
            subject,
            "nextSequence",
            start + count,
            int(root.find("{*}Header").get("nextSequence")),
        )

    def verify(self, agent, address, exercise):
        self.agent, self.base = agent, address
        station = STATIONS[agent]
        self.version = station.version
        source = (simulation.TARGET / agent / "Devices.xml").read_bytes()
        model = self.document("model", "Devices", source)
        probe = self.fetch("probe", "Devices", "probe")
        header = probe.find("{*}Header")
        self.versions[agent] = {
            "url": address,
            "agent": header.get("version"),
            "schema": self.version,
            "instanceId": header.get("instanceId"),
            "modelSha256": sha256(source).hexdigest(),
        }
        self.check("probe", "Pinned agent", "2.8.0.7", header.get("version"))
        expected = {node.get("id") for node in model.findall(".//{*}DataItem")}
        equipment = probe.find(f".//{{*}}Device[@name='{station.name}']")
        declared = {item.get("id") for item in equipment.findall(".//{*}DataItem")}
        self.check("probe", "Missing input items", [], sorted(expected - declared))

        current = self.fetch("current", "Streams", "current")
        h = current.find("{*}Header")
        self.check(
            "current",
            "Same agent instance",
            header.get("instanceId"),
            h.get("instanceId"),
        )
        stream = current.find(f".//{{*}}DeviceStream[@name='{station.name}']")
        observed = {
            obs.get("dataItemId"): obs for obs in stream.iter() if obs.get("dataItemId")
        }
        self.check("current", "All declared IDs", sorted(declared), sorted(observed))
        self.check(
            "current",
            "SHDR point order",
            [2.0, 2.1, 2.2],
            list(map(float, observed["current"].text.split())),
        )
        self.check(
            "current",
            "Time series metadata",
            ["3", "100"],
            [observed["current"].get(k) for k in ("sampleCount", "sampleRate")],
        )
        for item in equipment.findall(".//{*}DataItem[@statistic]"):
            key = item.get("id")
            self.check(
                "current", f"{key} duration", "1.5", observed[key].get("duration")
            )
        if self.agent == "reference":
            self.check(
                "current",
                "95 Fahrenheit in Celsius",
                "35",
                observed["temperature"].text,
            )
        if self.agent == "modern":
            self.check(
                "current",
                "Qualified event",
                f"{{{VENDORS['op']}}}Execution",
                observed["vendor_event"].tag,
            )
            for prefix, uri in VENDORS.items():
                self.check(
                    "current",
                    "Qualified extension",
                    f"{{{uri}}}Temperature",
                    observed[prefix + "_temperature"].tag,
                )
            self.check(
                "current",
                "Dataset",
                {"speed": "75", "station": "A", "feed": "2.5"},
                {entry.get("key"): entry.text for entry in observed["vars"]},
            )
            self.check(
                "current",
                "Table",
                {"G54": {"X": "1", "Y": "2"}, "G55": {"X": "4", "Y": "6"}},
                {
                    row.get("key"): {cell.get("key"): cell.text for cell in row}
                    for row in observed["offsets"]
                },
            )
        if self.agent == "v28":
            self.check(
                "current",
                "2.8 ELEVATION",
                "123.5",
                observed["elevation_mean_sea_level"].text,
            )

        first, last = int(h.get("firstSequence")), int(h.get("lastSequence"))
        self.window(
            "sample",
            self.fetch("sample", "Streams", f"sample?from={last - 3}&count=4"),
            last - 3,
            4,
        )
        query = urlencode({"path": "//DataItem[@id='voltage']", "at": last})
        filtered = self.fetch("filtered", "Streams", f"{station.name}/current?{query}")
        self.check(
            "filtered",
            "Device + XPath + at",
            [int(observed["voltage"].get("sequence"))],
            sequence(filtered),
        )

        query = urlencode(
            {"path": "//DataItem[@id='current']", "from": first, "count": 512}
        )
        series = self.fetch("series", "Streams", f"sample?{query}")
        self.check(
            "series",
            "Time series filter",
            ["current"],
            sorted(
                {
                    obs.get("dataItemId")
                    for obs in series.iter()
                    if obs.get("dataItemId")
                }
            ),
        )
        self.check(
            "series",
            "Initial unavailable observed",
            True,
            any(obs.text == "UNAVAILABLE" for obs in series.iter()),
            status="skip" if first > 1 else None,
            note=f"Buffer starts at {first}",
        )

        url = f"{self.base}/sample?from={last - 3}&count=2&interval=100&heartbeat=1000"
        for i, part in enumerate(multipart(url)):
            label = f"multipart-{i + 1}"
            root = self.document(label, "Streams", part)
            self.window(label, root, last - 3 + 2 * i, 2)

        assets = self.fetch("assets", "Assets", "assets")
        self.check(
            "assets",
            "Active asset count",
            int(assets.find("{*}Header").get("assetCount")),
            len(assets.findall("{*}Assets/*")),
        )
        error = self.fetch("error", "Error", "sample?from=0", 400)
        problem = error.find("{*}Errors/*")
        typed = self.version in ("2.7", "2.8")
        self.check(
            "error",
            "Error element",
            "OutOfRange" if typed else "Error",
            problem.tag.split("}")[-1],
        )
        self.check("error", "Error code", "OUT_OF_RANGE", problem.get("errorCode"))
        if self.agent == "behavior" and exercise:
            self.coded_message()

    def coded_message(self):
        try:
            simulation.send("behavior", "note|P01|Coded message")
            url = (
                self.base + "/current?" + urlencode({"path": "//DataItem[@id='note']"})
            )
            deadline = time.monotonic() + 5
            while True:
                code, body = read_response(url)
                note = ET.fromstring(body).find(".//{*}Message")
                if note is not None and note.text == "Coded message":
                    break
                if time.monotonic() > deadline:
                    raise TimeoutError("Coded message did not reach the behavior agent")
                time.sleep(0.05)
            self.document("message", "Streams", body)
            self.check(
                "message",
                "Coded SHDR message",
                [200, "P01"],
                [code, note.get("nativeCode")],
            )
        finally:
            simulation.send("behavior", "note||Check power")

    def client(self, addresses):
        args = [
            "java",
            "--class-path",
            HERE.parents[1] / "mtconnect-client/target/classes",
            HERE / "NativeClient.java",
        ]
        for agent, url in addresses.items():
            args.extend([url, STATIONS[agent].version, STATIONS[agent].name])
        result = subprocess.run(
            args, check=False, capture_output=True, text=True, timeout=120
        )
        print(result.stdout, end="")
        if result.returncode:
            print(result.stderr)
        for agent in addresses:
            self.agent, self.version = agent, STATIONS[agent].version
            prefix = f"{STATIONS[agent].name} {self.version} OK"
            line = next(
                (
                    line
                    for line in result.stdout.splitlines()
                    if line.startswith(prefix)
                ),
                None,
            )
            self.check(
                "client",
                "Java HTTP, XML, assets, errors and multipart",
                prefix,
                prefix if line else result.stderr or "No output",
                note=line,
            )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument(
        "--schemas", type=Path, default=os.getenv("MTC_XSD_DIR", str(DEFAULT_SCHEMAS))
    )
    parser.add_argument(
        "--no-xsd", action="store_true", help="Explicitly skip XSD checks"
    )
    parser.add_argument(
        "--strict", action="store_true", help="Fail also on known compatibility issues"
    )
    parser.add_argument(
        "--exercise", action="store_true", help="Send a coded SHDR message to behavior"
    )
    args = parser.parse_args()
    audit = Audit(args.output, None if args.no_xsd else args.schemas)
    if audit.schemas:
        audit.hashes["xlink.xsd"] = sha256(
            (audit.schemas / "Common/xlink.xsd").read_bytes()
        ).hexdigest()
    addresses = simulation.endpoints()
    data = {
        "host": "cppagent",
        "scenario": "native-exercise" if args.exercise else "native",
        "modelRevision": "2.8.0.7",
        "capturedAt": datetime.now(UTC).isoformat(),
        "agents": audit.versions,
        "schemas": audit.hashes,
        "checks": audit.checks,
    }
    for agent, url in addresses.items():
        try:
            audit.verify(agent, url, args.exercise)
        except Exception as error:  # noqa: BLE001 - report each agent independently.
            audit.check("protocol", "Completed", True, repr(error))
    audit.client(addresses)
    (args.output / "native.json").write_text(json.dumps(data, indent=2) + "\n")
    counts = Counter(check["status"] for check in audit.checks)
    print("Native checks", dict(counts))
    for row in audit.checks:
        if row["status"] == "fail" or args.strict and row["status"] == "known":
            print(row["agent"], row["subject"], row["check"], row["actual"])
    if counts["fail"] or (args.strict and counts["known"]):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
