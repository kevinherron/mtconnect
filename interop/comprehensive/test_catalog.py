"""Independent checks on the denominator, inheritance and source reconciliation."""

import unittest
from collections import Counter

import catalog
from catalog_sources import compare_vocab


class CatalogTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.model = catalog.build()
        cls.nodes = {node["id"]: node for node in cls.model["nodes"]}

    def test_published_model(self):
        self.assertEqual("http://opcfoundation.org/UA/MTConnect/v2/", self.model["uri"])
        self.assertEqual("2.00.01", self.model["version"])
        self.assertEqual(578, len(self.nodes))
        self.assertEqual(10, sum(n["abstract"] for n in self.nodes.values()))
        self.assertEqual(
            {"Optional": 156, "Mandatory": 63},
            Counter(n["rule"] for n in self.nodes.values() if "rule" in n),
        )
        types = [n for n in self.nodes.values() if n["kind"].endswith("Type")]
        self.assertEqual(277, len(types))
        self.assertTrue(all(n["citation"]["ref"].startswith("Table ") for n in types))
        self.assertEqual("amend", self.nodes[4326]["citation"]["doc"])
        self.assertEqual(237, self.model["csv"]["rows"])
        self.assertEqual(0, self.model["csv"]["matchingIds"])

    def test_inheritance_and_nested_declarations(self):
        component = self.nodes[2021]["declarations"]
        device = self.nodes[2015]["declarations"]
        self.assertIn(2022, component)
        self.assertIn(2022, device)
        self.assertIn(2023, component)
        self.assertNotIn(2023, device)
        self.assertIn(3668, device)
        self.assertEqual("Optional", self.nodes[2023]["rule"])
        self.assertEqual("Mandatory", self.nodes[3668]["rule"])
        self.assertEqual(2015, self.nodes[3668]["owner"])
        self.assertEqual("HasProperty", self.nodes[3668]["reference"])
        self.assertEqual("HasComponent", self.nodes[2028]["reference"])
        self.assertEqual("Organizes", self.nodes[2042]["reference"])

    def test_vocabulary_and_structures(self):
        self.assertEqual("JOG", self.nodes[2518]["token"])
        self.assertEqual("USEABLE", self.nodes[2604]["token"])
        self.assertEqual(2262, self.nodes[2170]["enum"])
        self.assertEqual(
            [0, 1, 2, 4, 5], [f["value"] for f in self.nodes[2234]["fields"]]
        )
        self.assertEqual(
            [("NativeCode", True), ("Text", False)],
            [(f["name"], f["optional"]) for f in self.nodes[2653]["fields"]],
        )
        self.assertEqual(2903, self.nodes[2653]["encodings"]["Default Binary"])
        self.assertEqual(2909, self.nodes[2637]["encodings"]["Default Binary"])
        self.assertFalse(self.nodes[2683]["symmetric"])

    def test_engineering_units(self):
        units = self.model["units"]
        self.assertEqual(32, len(units))
        self.assertIsNone(units["COUNT"]["id"])
        self.assertEqual(-1, units["VOLT_AMPERE_REACTIVE"]["id"])
        self.assertEqual(4408652, units["CELSIUS"]["id"])
        self.assertEqual(units["MILLIMETER"]["id"], units["MILLIMETER_3D"]["id"])
        self.assertNotEqual(
            units["MILLIMETER"]["display"], units["MILLIMETER_3D"]["display"]
        )

    def test_server_requirements(self):
        units = self.model["conformance"]
        self.assertEqual(
            {"Mandatory": 9, "Optional": 2}, Counter(u["level"] for u in units)
        )
        self.assertEqual(
            {u["id"] for u in units}, {r["unit"] for r in self.model["rules"]}
        )
        self.assertEqual(
            "superseded", next(u["disposition"] for u in units if u["id"] == "branches")
        )
        for rule in self.model["rules"]:
            self.assertTrue(
                rule["checks"] or rule["disposition"] in ("ambiguous", "superseded")
            )
            self.assertGreater(rule["citation"]["pdfPage"], rule["citation"]["page"])

    def test_detect_source_changes(self):
        prior = {"A": ["ON", "OFF"], "B": ["X"]}
        current = {"A": ["OFF", "ON"], "C": ["Y"]}
        self.assertEqual(
            {
                "B": {"added": [], "removed": ["X"]},
                "C": {"added": ["Y"], "removed": []},
            },
            compare_vocab(prior, current),
        )
        self.assertEqual(
            ["ELEVATION"],
            self.model["native"]["changesSince2.7"]["SampleEnum"]["added"],
        )

    def test_reject_broken_publisher_references(self):
        def parse(target, uri="test"):
            return catalog.parse_model(
                f"""
            <UANodeSet xmlns="test">
              <Models><Model ModelUri="test" Version="1" PublicationDate="today"/></Models>
              <NamespaceUris><Uri>{uri}</Uri></NamespaceUris>
              <UAObjectType NodeId="ns=1;i=1" BrowseName="1:X">
                <References>
                  <Reference ReferenceType="HasSubtype" IsForward="false">{target}</Reference>
                </References>
              </UAObjectType>
            </UANodeSet>""".encode()
            )

        with self.assertRaisesRegex(ValueError, "Cyclic type hierarchy"):
            parse("ns=1;i=1")
        with self.assertRaisesRegex(ValueError, "Broken reference"):
            parse("ns=1;i=2")
        with self.assertRaisesRegex(ValueError, "ModelUri"):
            parse("i=58", "wrong")
