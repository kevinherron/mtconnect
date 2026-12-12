"""Offline regressions for the native fixture generator, SHDR input and schema audit."""

import tempfile
import unittest
from collections import defaultdict
from pathlib import Path
from xml.etree import ElementTree as ET

import catalog
import native
import simulation
from machines import STATIONS, Machine


class Machines(unittest.TestCase):
    def test_stable_generated_documents_and_ports(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            simulation.generate(root / "a")
            simulation.generate(root / "b")
            for name, source in STATIONS.items():
                with self.subTest(agent=name):
                    a, b = (root / letter / name for letter in ("a", "b"))
                    for file in ("Devices.xml", "agent.cfg"):
                        self.assertEqual(
                            (a / file).read_bytes(), (b / file).read_bytes()
                        )
                    cfg = (a / "agent.cfg").read_text()
                    self.assertIn(f"SchemaVersion = {source.version}\n", cfg)
                    self.assertIn(
                        f"Port = {simulation.ADAPTER_PORT + source.offset}\n", cfg
                    )
                    device = ET.parse(a / "Devices.xml").find(".//{*}Device")
                    self.assertEqual(source.name, device.get("name"))
                    self.assertEqual(f"mtc-{name}", device.get("uuid"))

    def test_local_references_and_unique_items(self):
        for name in STATIONS:
            with self.subTest(agent=name):
                machine = Machine(name)
                identifiers = [
                    e.get("id") for e in machine.document.iter() if e.get("id")
                ]
                self.assertEqual(len(identifiers), len(set(identifiers)))
                components = {
                    e.get("id") for e in machine.device.findall(".//Components/*")
                }
                parts = {e.get("id") for e in machine.device.iter("Composition")}
                declarations = {e.get("id") for e in machine.device.iter("DataItem")}
                self.assertEqual(declarations, set(machine.values))
                for e in machine.device.iter():
                    for attr, targets in [
                        ("componentId", components),
                        ("compositionId", parts),
                        ("dataItemId", declarations),
                    ]:
                        if attr in e.attrib:
                            self.assertIn(e.get(attr), targets)
                    if e.tag == "DataItemRef":
                        self.assertIn(e.get("idRef"), declarations)
                    elif e.tag == "ComponentRef":
                        self.assertIn(e.get("idRef"), components)
                for group in machine.device.iter("DataItems"):
                    signatures = {
                        tuple(
                            item.get(attr)
                            for attr in (
                                "type",
                                "category",
                                "subType",
                                "representation",
                                "compositionId",
                                "statistic",
                                "coordinateSystem",
                            )
                        )
                        for item in group
                    }
                    self.assertEqual(len(group), len(signatures))

    def test_all_published_controlled_values_reachable(self):
        reachable = defaultdict(set)
        for name in ("reference", "modern"):
            model = Machine(name)
            steps = list(simulation.enum_steps(name))
            for key, labels in model.choices.items():
                item = model.device.find(f".//DataItem[@id='{key}']")
                emitted = [step[key] for _, step in steps if key in step]
                self.assertEqual(labels, emitted)
                self.assertEqual(model.values[key], emitted[0])
                reachable[item.get("type")].update(emitted)

        nodes = {node["id"]: node for node in catalog.build()["nodes"]}
        expected = {
            item["token"]: {f["name"] for f in nodes[item["enum"]]["fields"]}
            for item in nodes.values()
            if item["group"] == "controlled"
        }
        self.assertEqual(expected, reachable)

    def test_reset_and_device_replacement(self):
        current = Machine("behavior")
        payloads = dict(
            row.split("|", 1) for row in simulation.frames("behavior", "reset")
        )
        self.assertEqual(current.values, payloads)
        for command, added, removed, kind in [
            ("replace", "gauged", "rpm", "LINE_NUMBER"),
            ("restore", "rpm", "gauged", "BLOCK_COUNT"),
        ]:
            (frame,) = simulation.frames("behavior", command)
            begin, body, end = frame.splitlines()
            self.assertEqual(begin, f"* deviceModel: {end}")
            updated = ET.fromstring(body)
            self.assertEqual(current.device.attrib, updated.attrib)
            items = {item.get("id"): item for item in updated.iter("DataItem")}
            self.assertIn(added, items)
            self.assertNotIn(removed, items)
            self.assertEqual(kind, items["count"].get("type"))

    def test_no_accidental_schema_exemptions(self):
        missing = "Element '{s}AmperageTimeSeries': The attribute 'sampleCount' is required but missing."
        self.assertIsNotNone(native.known_issue("2.7", "series", missing))
        self.assertIsNone(native.known_issue("2.7", "current", missing))
        self.assertIsNone(
            native.known_issue(
                "2.7", "series", missing.replace("sampleCount", "timestamp")
            )
        )
        coded = "Element '{s}Message', attribute 'nativeCode': The attribute 'nativeCode' is not allowed."
        self.assertIsNotNone(native.known_issue("2.7", "message", coded))
        self.assertIsNone(
            native.known_issue("2.7", "message", coded.replace("nativeCode", "foo"))
        )
        self.assertIsNone(native.known_issue("1.4", "message", coded))
        axis = "Element '{s}AxisInterlock': [facet 'enumeration'] The value 'ERROR' is illegal."
        self.assertIsNone(native.known_issue("1.4", "current", axis))


if __name__ == "__main__":
    unittest.main()
