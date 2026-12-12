# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Negative controls for the independent verifier. No network or Java needed."""

import json
import struct
import tempfile
import unittest
from datetime import UTC, datetime, timedelta
from pathlib import Path
from xml.etree import ElementTree as ET

from asyncua import ua

import catalog
import suite
from expectations import (
    INSTANCES,
    Vocabulary,
    decode,
    entries,
    expected_value,
    graph,
    instant,
    metadata,
    segment,
)
from verify import Checks, fingerprint
from wire import Wire, render

STAMP = datetime(2026, 12, 11, 12, 34, 56, tzinfo=UTC)
VOCAB = Vocabulary(catalog.build())


class GatewayCoverageTests(unittest.TestCase):
    def test_requires_all_five_ignition_phases_and_positive_evidence(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)

            def write(prefix, phase, *, host="ignition", status="pass"):
                (output / f"{prefix}capture.json").write_text(
                    json.dumps({"host": host, "scenario": phase, "complete": True})
                )
                (output / f"{prefix}checks.json").write_text(
                    json.dumps([{"check": "Value", "status": status}])
                )

            write("", "snapshot")
            write("enum-", "enum-sweep")
            write("subscriptions-", "subscriptions")
            write("behavior-", "controlled HTTP")
            with self.assertRaisesRegex(ValueError, "all five Ignition"):
                suite.ignition_coverage(output)
            write("cpp-", "cpp-transitions", host="standalone")
            with self.assertRaisesRegex(ValueError, "all five Ignition"):
                suite.ignition_coverage(output)
            for status in ("skip", "fail"):
                write("cpp-", "cpp-transitions", status=status)
                with self.assertRaisesRegex(ValueError, "Ignition comparison"):
                    suite.ignition_coverage(output)


def mill():
    device = ET.parse(Path(__file__).resolve().parents[1] / "mill/mill.xml").getroot()
    root = ET.Element("MTConnectDevices")
    ET.SubElement(root, "Devices").append(device)
    return root


class NativeTests(unittest.TestCase):
    def setUp(self):
        self.probe = mill()
        self.assets = ET.Element("MTConnectAssets")

    def mapping(self):
        nodes = graph("Test / α", self.probe, self.assets, VOCAB)
        return {node.subject: node for node in nodes.values()}

    def test_references_resolve_forward_by_xml_id(self):
        nodes = self.mapping()
        self.assertEqual(
            "agent/Test%20%2F%20%CE%B1/device/mill-01/item/temp", nodes["temp"].path
        )
        self.assertEqual("MotorTemperature", nodes["temp"].label)
        self.assertEqual("AverageTemperatureTimeSeries", nodes["series"].label)
        self.assertEqual("Linear[X]", nodes["x"].label)
        self.assertEqual(
            nodes["axes"].links["HasMTReference"], {nodes["temp"].path, nodes["x"].path}
        )
        self.assertEqual(nodes["temp"].links["HasMTComposition"], {nodes["motor"].path})
        self.assertEqual(nodes["temp"].links["HasCondition"], {nodes["system"].path})
        self.assertEqual(nodes["system"].links["HasMTSource"], {nodes["temp"].path})
        self.assertEqual(nodes["series"].links["HasMTSource"], {nodes["temp"].path})
        self.assertEqual(metadata(nodes["temp"], VOCAB)["EURange"], [0.0, 90.0])
        self.assertNotIn("EURange", metadata(nodes["path"], VOCAB))

    def test_asset_membership_requires_matching_device_uuid(self):
        assets = ET.SubElement(self.assets, "Assets")
        ET.SubElement(assets, "CuttingTool", deviceUuid="mill-01", assetId="A")
        ET.SubElement(assets, "CuttingTool", deviceUuid="other", assetId="B")
        ET.SubElement(
            assets, "CuttingTool", deviceUuid="mill-01", assetId="C", removed="true"
        )
        nodes = self.mapping()
        self.assertEqual(nodes["mill"].links["HasMTReference"], {nodes["A"].path})
        self.assertNotIn("C", nodes)

    def test_asset_identities_units_and_qualified_fields(self):
        assets = ET.fromstring("""<MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7"
          xmlns:v="urn:vendor"><Assets>
          <CuttingTool assetId="EM-12" serialNumber="0012" timestamp="2026-12-11T12:34:56Z">
            <CuttingToolArchetypeReference>template</CuttingToolArchetypeReference>
            <CuttingToolLifeCycle>
              <v:ToolLife type="MINUTES">007</v:ToolLife>
              <ToolLife type="MINUTES">86</ToolLife>
              <CuttingItems count="1"><CuttingItem indices="01">
                <CutterStatus><Status>USED</Status><Status>AVAILABLE</Status></CutterStatus>
                <ItemLife type="PART_COUNT" warning="invalid">15</ItemLife>
                <ItemLife type="MINUTES" warning="80">72</ItemLife>
                <Measurements><CuttingDiameter nominal="50.038">49.9999</CuttingDiameter></Measurements>
              </CuttingItem></CuttingItems>
            </CuttingToolLifeCycle>
          </CuttingTool>
          <CuttingToolArchetype assetId="template"/>
          <v:CuttingTool assetId="vendor"/>
          </Assets></MTConnectAssets>""")
        nodes = graph("lab", self.probe, assets, VOCAB)
        base = "agent/lab/asset/"
        self.assertEqual("MTAssetType", nodes[base + "vendor"].definition)
        tool = nodes[base + "EM-12"]
        self.assertEqual({base + "template"}, tool.links["HasMTReference"])
        self.assertEqual("0012", metadata(tool, VOCAB)["SerialNumber"])
        life = tool.path + "/LifeCycle"
        self.assertEqual(86.0, nodes[life + "/ToolLife/MINUTES"].expected)
        item = life + "/CuttingItems/CuttingItem/01"
        self.assertEqual(["USED", "AVAILABLE"], nodes[item + "/CutterStatus"].expected)
        counter = nodes[item + "/ItemLife/MINUTES"]
        self.assertEqual(STAMP, counter.timestamp)
        self.assertEqual(72.0, counter.expected)
        self.assertEqual(80.0, metadata(counter, VOCAB)["Warning"])
        self.assertEqual(
            5065038, metadata(counter, VOCAB)["EngineeringUnits"]["unitId"]
        )
        part_count = metadata(nodes[item + "/ItemLife/PART_COUNT"], VOCAB)
        self.assertIsNone(part_count["Warning"])
        self.assertNotIn("EngineeringUnits", part_count)
        diameter = nodes[item + "/Measurements/CuttingDiameter"]
        self.assertEqual("MTMeasurementType", diameter.definition)
        self.assertEqual(49.9999, diameter.expected)
        self.assertEqual(50.038, metadata(diameter, VOCAB)["Nominal"])
        self.assertEqual(
            5066068, metadata(diameter, VOCAB)["EngineeringUnits"]["unitId"]
        )

    def test_measurement_codes_explicit_units_and_scoped_attributes(self):
        assets = ET.fromstring("""<MTConnectAssets xmlns:v="urn:vendor"><Assets>
          <CuttingTool assetId="tool"><CuttingToolLifeCycle><Measurements>
            <CuttingDiameter code="D/1" units="DEGREE" minimum="1" maximum="2">1.5</CuttingDiameter>
            <CuttingDiameter code="D/1" units="INCH" minimum="1" v:maximum="2">2</CuttingDiameter>
          </Measurements></CuttingToolLifeCycle></CuttingTool>
          <RawMaterial assetId="stock" name="steel" type="custom"/>
          <v:CuttingTool assetId="vendor" name="other" type="custom" toolId="T"/>
          </Assets></MTConnectAssets>""")
        nodes = graph("lab", self.probe, assets, VOCAB)
        base = "agent/lab/asset/"
        path = base + "tool/LifeCycle/Measurements/CuttingDiameter/D%2F1"
        self.assertEqual("CuttingDiameter[D/1]", nodes[path].label)
        first = metadata(nodes[path], VOCAB)
        self.assertEqual("D/1", first["Code"])
        self.assertEqual("DEGREE", first["Units"])
        self.assertEqual("°", first["EngineeringUnits"]["displayName"])
        self.assertEqual([1.0, 2.0], first["EURange"])
        second = metadata(nodes[path + "/#2"], VOCAB)
        self.assertEqual(-1, second["EngineeringUnits"]["unitId"])
        self.assertNotIn("EURange", second)
        stock = metadata(nodes[base + "stock"], VOCAB)
        self.assertEqual("steel", stock["Name"])
        self.assertNotIn("Type", stock)
        self.assertEqual(
            {"AssetId", "AssetType"}, set(metadata(nodes[base + "vendor"], VOCAB))
        )

    def test_date_only_never_uses_workstation_timezone(self):
        self.assertEqual("2026-01-01T00:00:00+00:00", instant("2026-01-01").isoformat())
        self.assertEqual(
            "2025-12-31T22:00:00+00:00", instant("2026-01-01+02:00").isoformat()
        )

    def test_duplicate_id_rejected(self):
        self.probe.find(".//DataItem[@id='temp']").set("id", "xpos")
        with self.assertRaisesRegex(ValueError, "Duplicate native identity"):
            self.mapping()

    def test_qualified_content_fingerprint(self):
        a = ET.fromstring('<a:Entry xmlns:a="a" key="x" id="6"/>')
        b = ET.fromstring('<Entry xmlns="a" id="6" key="x"/>')
        c = ET.fromstring('<Entry xmlns="b" id="6" key="x"/>')
        self.assertEqual(fingerprint(a), fingerprint(b))
        self.assertNotEqual(fingerprint(a), fingerprint(c))
        self.assertNotEqual(
            fingerprint(ET.fromstring("<Asset>head<X/>tail</Asset>")),
            fingerprint(ET.fromstring("<Asset>head<X/></Asset>")),
        )

    def test_time_series_cardinality_and_last_point(self):
        series = self.mapping()["series"]
        obs = ET.fromstring(
            '<TemperatureTimeSeries sampleCount="3" sampleRate="25">3.5 2 1</TemperatureTimeSeries>'
        )
        self.assertEqual((1.0, "Good", 0), expected_value(series, obs, VOCAB, {}))
        self.assertEqual(25.0, metadata(series, VOCAB, obs)["SampleRate"])
        obs.set("sampleCount", "2")
        with self.assertRaisesRegex(ValueError, "sampleCount"):
            expected_value(series, obs, VOCAB, {})

    def test_table_compares_cell_values_and_row_keys(self):
        table = ET.fromstring(
            '<Table><Entry key="G1"><Cell key="Z">1</Cell><Cell key="X">7</Cell></Entry></Table>'
        )
        self.assertEqual(entries(table), [("G1", [("X", "7"), ("Z", "1")])])
        self.assertNotEqual(
            entries(table), entries(ET.fromstring('<Table><Entry key="G1"/></Table>'))
        )

    def test_message_mask_and_invalid_binary_data(self):
        plain = struct.pack("<Ii", 0, 2) + b"OK"
        coded = struct.pack("<Ii", 1, 1) + b"A" + struct.pack("<i", 2) + b"OK"
        kind = "MessageDataType"
        self.assertEqual({"NativeCode": None, "Text": "OK"}, decode(plain, kind))
        self.assertEqual({"NativeCode": "A", "Text": "OK"}, decode(coded, kind))
        for invalid in (
            plain + b"!",
            coded[:-1],
            struct.pack("<I", 2),
            struct.pack("<Ii", 0, -2),
        ):
            with self.assertRaises(ValueError):
                decode(invalid, kind)

    def test_long_identity_hashes_original_utf8(self):
        self.assertEqual(
            "~" + "66497326b0848b8f8dbe8e1f26a432718d54d408abe1e69beb6e5a4d69d0ac3f",
            segment("A" * 513),
        )
        self.assertEqual(512, len(segment("A" * 512)))


class WireTests(unittest.TestCase):
    def setUp(self):
        # Intentionally permute namespace indexes and include unrelated host data.
        self.wire = Wire(
            None, ["standard", INSTANCES, "other", VOCAB.uri, "urn:vendor"], VOCAB
        )
        self.checks = Checks(self.wire)
        nodes = graph("lab", mill(), ET.Element("MTConnectAssets"), VOCAB)
        self.items = {n.subject: n for n in nodes.values()}

    def record(self, name):
        return next(row for row in self.checks.records if row["check"] == name)

    def test_host_namespace_and_root_are_resolved_separately(self):
        wire = Wire(
            None,
            ["standard", "host", "model", "items"],
            VOCAB,
            model_uri="model",
            instance_uri="items",
        )
        self.assertEqual(ua.NodeId("devices", 3), wire.root(None))
        self.assertEqual(ua.NodeId("x;y", 1), wire.root("nsu=host;s=x;y"))
        self.assertEqual(ua.NodeId(123, 1), wire.root("ns=1;i=123"))
        self.assertEqual(ua.NodeId(123, 2), wire.resolve("ns=1;i=123"))
        with self.assertRaises(ValueError):
            wire.root("nsu=other;s=x")

    def test_wrong_enum_index_and_timestamp_are_both_detected(self):
        item = self.items["execution"]
        obs = ET.Element("Execution", timestamp=STAMP.isoformat())
        obs.text = "ACTIVE"
        self.wire.data[self.wire.instance(item.path)]["Value"] = ua.DataValue(
            Value=ua.Variant(1, ua.VariantType.UInt32),
            SourceTimestamp=STAMP + timedelta(seconds=1),
            ServerTimestamp=STAMP,
        )
        self.checks.observation(item, [obs], {})
        self.assertEqual("fail", self.record("Value")["status"])
        self.assertEqual(0, self.record("Value")["expected"])
        self.assertEqual("fail", self.record("SourceTimestamp")["status"])
        self.assertEqual("pass", self.record("VariantType")["status"])

    def test_correct_life_reading_requires_double_good_and_asset_time(self):
        assets = ET.fromstring("""<MTConnectAssets><Assets>
          <CuttingTool assetId="T" timestamp="2026-12-11T12:34:56Z">
            <CuttingToolLifeCycle><ToolLife type="MINUTES">86</ToolLife></CuttingToolLifeCycle>
          </CuttingTool></Assets></MTConnectAssets>""")
        nodes = graph("lab", mill(), assets, VOCAB)
        counter = nodes["agent/lab/asset/T/LifeCycle/ToolLife/MINUTES"]
        for variant, status, stamp, expected in (
            ("Double", "Good", STAMP, "pass"),
            ("Int32", "Good", STAMP, "fail"),
            ("Double", "Uncertain", STAMP, "fail"),
            ("Double", "Good", STAMP - timedelta(seconds=1), "fail"),
        ):
            self.wire.data[self.wire.instance(counter.path)]["Value"] = ua.DataValue(
                Value=ua.Variant(86, ua.VariantType[variant]),
                StatusCode=ua.StatusCode(getattr(ua.StatusCodes, status)),
                SourceTimestamp=stamp,
            )
            self.checks.asset_value(counter)
            self.assertEqual(expected, self.checks.records[-1]["status"])

    def test_wrong_binary_encoding_detected_even_with_correct_body(self):
        item = self.items["path"]
        obs = ET.Element("PathPosition", timestamp=STAMP.isoformat())
        obs.text = "1 2"
        payload = ua.ExtensionObject(
            TypeId=self.wire.published(2903),
            Body=struct.pack("<ddd", 1, 2, float("nan")),
        )
        self.wire.data[self.wire.instance(item.path)]["Value"] = ua.DataValue(
            Value=ua.Variant(payload, ua.VariantType.ExtensionObject),
            SourceTimestamp=STAMP,
            ServerTimestamp=STAMP,
        )
        self.checks.observation(item, [obs], {})
        self.assertEqual("fail", self.record("Binary encoding")["status"])
        self.assertEqual("pass", self.record("Value")["status"])
        self.assertEqual("NaN", self.record("Value")["actual"]["Z"])

    def test_misclassified_zero_is_not_unavailable(self):
        item = self.items["temp"]
        obs = ET.Element("Temperature", timestamp=STAMP.isoformat())
        obs.text = "UNAVAILABLE"
        self.wire.data[self.wire.instance(item.path)]["Value"] = ua.DataValue(
            Value=ua.Variant(0.0, ua.VariantType.Double),
            SourceTimestamp=STAMP,
            ServerTimestamp=STAMP,
        )
        self.checks.observation(item, [obs], {})
        self.assertEqual("fail", self.record("Value")["status"])
        self.assertEqual("fail", self.record("StatusCode")["status"])
        self.assertFalse(self.record("Value")["meaningful"])

    def test_duplicate_reference_detected_but_unrelated_namespace_ignored(self):
        wire = self.wire
        node = self.items["system"]
        source = self.items["temp"]
        ref_type = wire.type_id("HasMTSource")
        forward = ua.ReferenceDescription(
            ReferenceTypeId=ref_type, IsForward=True, NodeId=wire.instance(source.path)
        )
        foreign = ua.ReferenceDescription(
            ReferenceTypeId=wire.type_id("Organizes"),
            IsForward=True,
            NodeId=ua.NodeId("other", 2),
        )
        wire.links[wire.instance(node.path)] = [forward, foreign, forward]
        self.checks.relationships(node, {})
        self.assertEqual("fail", self.record("HasMTSource")["status"])
        self.assertEqual(["HasMTSource"], [r["check"] for r in self.checks.records])

    def test_vendor_cannot_reuse_native_class_despite_equal_local_name(self):
        node = self.items["temp"]
        wire = self.wire
        edge = ua.ReferenceDescription(
            ReferenceTypeId=wire.type_id("HasMTClassType"),
            IsForward=True,
            NodeId=wire.published(2325),
            NodeClass=ua.NodeClass.ObjectType,
            BrowseName=ua.QualifiedName("TemperatureClassType", wire.mi),
        )
        wire.links[wire.instance(node.path)] = [edge]
        self.checks.extension(
            node,
            "HasMTClassType",
            "TemperatureClassType",
            "MTDataItemClassType",
            "urn:vendor",
        )
        self.assertEqual("fail", self.record("HasMTClassType")["status"])
        self.assertEqual("ns=3;i=2325", render(edge.NodeId))

    def test_sparse_enum_preserves_the_hole(self):
        item = self.items["execution"]
        item.source.set("type", "OPEN_DOOR")
        values = metadata(item, VOCAB)
        self.assertIsNone(values["EnumStrings"][3])
        self.assertEqual("READY", values["EnumStrings"][5])
        self.assertNotIn(3, dict(values["EnumValues"]))


if __name__ == "__main__":
    unittest.main()
