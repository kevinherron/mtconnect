"""Negative controls for coverage calculations, independent of Docker and asyncua."""

import unittest

import catalog
from coverage_report import floor, regressions, summarize


def check(name, *keys, status="pass", kind="item", **context):
    return {
        "agent": "reference",
        "subject": "valve",
        "vocabulary": keys,
        "check": name,
        "status": status,
        "kind": kind,
        **context,
    }


class CoverageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.model = catalog.build()

    def report(self, *checks):
        summary = summarize(self.model, checks)
        self.rows = {row["key"]: row for row in summary["rows"]}
        self.rules = {row["id"]: row for row in summary["rules"]}
        return summary

    def test_inventory_survives_empty_capture(self):
        summary = self.report()
        self.assertEqual(578 + 102 + 32, len(self.rows))
        self.assertEqual(113, summary["classes"]["total"])
        self.assertEqual(0, summary["classes"]["verified"])
        self.assertEqual(70, summary["groups"]["subclass"]["total"])
        self.assertEqual(31, summary["groups"]["unit"]["total"])
        self.assertEqual(72, summary["controlledValues"]["total"])
        self.assertEqual({"verified": 0, "total": 130}, summary["controlledPairs"])
        self.assertEqual("ambiguous", self.rows["i=2427"]["status"])
        self.assertEqual("unsupported", self.rules["vector-series"]["status"])
        self.assertEqual("superseded", self.rules["branches"]["status"])

    def test_publication_alone_cannot_prove_conversion(self):
        self.report(
            check("Published node", "i=2149", kind="model"),
            check(
                "Enumeration fields",
                "i=2198",
                kind="model",
                subject="i=2198",
                expected=[{"name": "AVAILABLE", "value": 0}],
            ),
        )
        for key in ("i=2149", "i=2198:AVAILABLE"):
            self.assertTrue(self.rows[key]["published"])
            self.assertFalse(self.rows[key]["implemented"])
            self.assertFalse(self.rows[key]["verified"])
            self.assertFalse(self.rows[key]["instantiated"])

    def test_quality_alone_is_not_a_numeric_enum_payload(self):
        self.report(
            check("HasMTClassType", "i=2149"),
            check("Value", "i=2149", "i=2198:UNAVAILABLE", meaningful=False),
            check("Unavailable status"),
        )
        self.assertTrue(self.rows["i=2149"]["verified"])
        self.assertFalse(self.rows["i=2149"]["meaningful"])
        self.assertFalse(self.rows["i=2198:UNAVAILABLE"]["verified"])
        self.assertEqual("ambiguous", self.rows["i=2198:UNAVAILABLE"]["status"])
        self.assertEqual("pass", self.rules["unavailable"]["status"])

    def test_shared_enum_values_do_not_transfer_between_classes(self):
        summary = self.report(
            check("Value", "i=2146", "i=2197:ACTIVE", meaningful=True),
            check("Value", "i=2146", "i=2197:ACTIVE", meaningful=True),
        )
        self.assertEqual(1, summary["controlledValues"]["verified"])
        self.assertEqual(1, summary["controlledPairs"]["verified"])
        self.assertEqual("pass", self.rows["i=2146"]["values"][0]["status"])
        self.assertEqual("unverified", self.rows["i=2155"]["values"][0]["status"])
        self.assertEqual([0, 1], self.rows["i=2197:ACTIVE"]["checks"])

    def test_an_incorrect_timestamp_defeats_a_matching_value(self):
        summary = self.report(
            check("HasMTClassType", "i=2146"),
            check("Value", "i=2146", "i=2197:ACTIVE", meaningful=True),
            check("ServerTimestamp", status="fail"),
            check("VariantType"),
        )
        self.assertEqual("fail", self.rows["i=2146"]["status"])
        self.assertFalse(self.rows["i=2197"]["verified"])
        self.assertEqual("fail", self.rows["i=2197:ACTIVE"]["status"])
        self.assertEqual(0, summary["controlledPairs"]["verified"])

    def test_do_not_join_checks_by_native_id_alone(self):
        self.report(
            check("HasMTClassType", "i=2341", scenario="run", host="standalone"),
            check(
                "Value", "i=2341", meaningful=True, scenario="run", host="standalone"
            ),
            check("StatusCode", status="fail", scenario="repeat", host="standalone"),
            check("StatusCode", status="fail", scenario="run", host="other"),
        )
        self.assertEqual("pass", self.rows["i=2341"]["status"])
        self.assertEqual([0, 1], self.rows["i=2341"]["checks"])

    def test_join_probe_and_current_in_the_same_capture(self):
        self.report(
            check("Value", "i=2341", meaningful=True, fixture="mill-current.xml"),
            check("StatusCode", fixture="mill-probe.xml"),
            check("SourceTimestamp", phase="other"),
        )
        self.assertEqual([0, 1], self.rows["i=2341"]["checks"])

    def test_clock_time_event_is_not_a_sample(self):
        self.report(
            check("HasMTClassType", "i=2279"),
            check("Value", "i=2433", meaningful=True),
        )
        self.assertFalse(self.rows["i=2279"]["meaningful"])
        self.assertTrue(self.rows["i=2279"]["verified"])
        self.assertIn("ISO", self.rows["i=2279"]["note"])
        self.assertEqual([], self.rules["clock-time"]["checks"])

    def test_disconnection_delivered_by_subscription(self):
        self.report(
            check(
                "Retained monitored item",
                "i=2341",
                kind="subscription",
                expected=["BadNoCommunication", None],
            )
        )
        self.assertTrue(self.rows["i=2341"]["subscription"])
        self.assertFalse(self.rows["i=2341"]["meaningful"])

    def test_require_both_instance_shape_and_value(self):
        value = check("EngineeringUnits", "unit:CELSIUS")
        self.report(value, check("Instance declaration", "i=2028"))
        self.assertEqual("unverified", self.rows["unit:CELSIUS"]["status"])
        self.assertTrue(self.rows["i=2028"]["verified"])
        self.report(value, check("EngineeringUnits declaration", "unit:CELSIUS"))
        self.assertTrue(self.rows["unit:CELSIUS"]["verified"])
        self.assertFalse(self.rows["unit:CELSIUS"]["meaningful"])

    def test_rule_status_and_target_filters(self):
        self.report(
            check("HasMTReference", "i=2672", kind="asset"),
            check("Enum fallback", "i=2262"),
            check("Value", "i=2429", meaningful=True),
            check("StatusCode"),
        )
        self.assertEqual("unverified", self.rules["reference"]["status"])
        self.assertFalse(self.rows["i=2262"]["verified"])
        self.assertEqual("partial", self.rules["sample-value"]["status"])
        self.assertEqual("unverified", self.rules["event-value"]["status"])

    def test_floor_catches_swapped_mappings_and_drift(self):
        first = floor(self.model, self.report(check("HasMTClassType", "i=2341")))
        second = floor(self.model, self.report(check("HasMTClassType", "i=2325")))
        second["digest"]["native"] = "new"
        self.assertEqual([], list(regressions(first, first)))
        errors = list(regressions(first, second))
        self.assertIn("Lost verified: i=2341", errors)
        self.assertTrue(any("native changed" in e for e in errors))

    def test_invalid_inputs_fail_closed(self):
        with self.assertRaisesRegex(ValueError, "Unknown vocabulary"):
            self.report(check("Value", "i=1234567"))
        with self.assertRaisesRegex(ValueError, "Unknown assertion status"):
            self.report(check("Value", status="passed"))
