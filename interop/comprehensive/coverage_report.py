"""Measure independent wire evidence. Fail on a failed check or lost coverage."""

import argparse
import json
from collections import Counter, defaultdict
from hashlib import sha256
from pathlib import Path

import catalog

FLOOR = Path(__file__).with_name("coverage-floor.json")
CLASSES = ("sample", "controlled", "numeric", "string", "condition", "other")
DIMENSIONS = (
    "published",
    "implemented",
    "instantiated",
    "meaningful",
    "verified",
    "subscription",
    "event",
)
OBSERVATION = {
    "StatusCode",
    "SourceTimestamp",
    "ServerTimestamp",
    "VariantType",
    "SemanticsChanged",
    "Binary encoding",
    "ValueAsText",
    "Unavailable status",
}
EVENT_FIELDS = {
    "Condition fields",
    "Explicit Unavailable",
    "Message fields",
    "Source DataItemId",
}
ENUM_FIELDS = {
    "Category",
    "CoordinateSystem",
    "Representation",
    "Statistic",
    "ResetTrigger",
    "ResetTriggeredReason",
    "Condition fields",
    "Explicit Unavailable",
}


def group_of(node):
    if node["group"]:
        return node["group"]
    if node["abstract"]:
        return "abstract"
    if "rule" in node:
        return "property"
    if node.get("typeDefinition") == "i=76":
        return "encoding"
    if node["kind"] == "DataType":
        return "enum" if node["parent"] == "i=29" else "structure"
    return {
        "ReferenceType": "reference",
        "VariableType": "variableType",
        "ObjectType": "objectType",
    }.get(node["kind"], "model")


def vocabulary(model):
    for node in model["nodes"]:
        key = f"i={node['id']}"
        group = group_of(node)
        yield key, node["name"], group, node
        if group == "enum":
            for field in node["fields"]:
                yield (
                    f"{key}:{field['name']}",
                    f"{node['name']}.{field['name']}",
                    "enumValue",
                    field,
                )
    for name, unit in model["units"].items():
        yield (
            "unit:" + name,
            name,
            "unit" if unit["id"] is not None else "unitless",
            unit,
        )


def instance(c):
    # A probe and a current document can describe the same live instance.
    # Scope joins by host, path and scenario even when native IDs repeat.
    return tuple(
        c.get(k)
        for k in ("host", "phase", "agent", "device", "node", "subject", "scenario")
    )


class Evidence:
    """Index check positions, preserving order for the offline drill-down."""

    def __init__(self, model, checks):
        self.checks = checks
        self.by_key = defaultdict(set)
        self.by_check = defaultdict(list)
        self.by_instance = defaultdict(set)
        self.keys = defaultdict(set)
        known = {key for key, *_ in vocabulary(model)}
        observations = defaultdict(set)
        for i, c in enumerate(checks):
            if c["status"] not in (
                "pass",
                "fail",
                "skip",
                "skipped",
                "ambiguous",
                "unsupported",
            ):
                raise ValueError(f"Unknown assertion status: {c['status']}")
            ident = instance(c)
            self.by_check[c["check"]].append(i)
            self.by_instance[ident].add(c["check"])
            keys = set(c.get("vocabulary", []))
            if c["check"] == "Enumeration fields":
                keys.update(
                    f"{c['subject']}:{field['name']}" for field in c["expected"]
                )
            if keys - known:
                raise ValueError(
                    f"Unknown vocabulary keys on check {i}: {sorted(keys - known)}"
                )
            # An exact enum value also exercises its parent DataType.
            keys.update(k.partition(":")[0] for k in list(keys) if k.startswith("i="))
            if c["check"] == "Value":
                observations[ident].update(keys)
            self.keys[ident].update(keys)
            for key in keys:
                self.by_key[key].add(i)

        # A bad timestamp or quality makes a value comparison incomplete,
        # even if the decoded number matches. Attach only checks for that
        # observation, never every property or sibling on the machine.
        for name in OBSERVATION:
            for i in self.by_check[name]:
                for key in observations[instance(checks[i])]:
                    self.by_key[key].add(i)


def observation(c):
    """A quality transition or a missing sample is not a converted value."""
    if c.get("meaningful") is not None:
        return c["meaningful"]
    if c["check"] == "Retained monitored item":
        return c["expected"][0] == "Good" and c["expected"][1] is not None
    return c["kind"] == "subscription" or c["check"] in (
        "Condition fields",
        "Message fields",
    )


def confirmation(group, name, passed):
    """Require positive evidence specific to the kind of mapping."""
    names = {c["check"] for c in passed}
    value = any(c["check"] == "Value" and observation(c) for c in passed)
    if group in CLASSES:
        return "HasMTClassType" in names
    if group == "subclass":
        return "HasMTSubClassType" in names
    if group in ("objectType", "component", "variableType"):
        return "HasTypeDefinition" in names or (
            name in ("MTConditionEventType", "MTMessageEventType")
            and bool({"Condition fields", "Message fields"} & names)
        )
    if group == "unit":
        return {"EngineeringUnits", "EngineeringUnits declaration"} <= names
    if group == "unitless":
        return "COUNT units" in names
    if group == "reference":
        return name in names
    if group == "property":
        return (
            {name, name + " declaration"} <= names
            or "Instance declaration" in names
            or bool(EVENT_FIELDS & names)
        )
    if group in ("enum", "enumValue"):
        return value or bool(names & ENUM_FIELDS)
    if group == "structure":
        return value and {"Binary encoding", "DataType"} <= names
    if group == "encoding":
        return "Binary encoding" in names
    return False


def summarize_row(evidence, key, name, group, definition):
    indices = sorted(evidence.by_key[key])
    records = [evidence.checks[i] for i in indices]
    static = [c for c in records if c["kind"] == "model"]
    passed = [c for c in records if c["status"] == "pass" and c["kind"] != "model"]
    publication = "Enumeration fields" if group == "enumValue" else "Published node"
    published = any(c["check"] == publication and c["status"] == "pass" for c in static)
    confirmed = confirmation(group, name, passed)
    subscription = any(c["kind"] == "subscription" for c in passed)
    event = any(c["kind"] == "event" for c in passed)
    meaningful = any(observation(c) for c in passed)
    if group in ("enum", "enumValue", "property"):
        meaningful = confirmed and any(
            c["check"] != "Instance declaration" for c in passed
        )

    failed = any(c["status"] == "fail" for c in records)
    verified = confirmed and not failed
    note = definition.get("note", "")
    if failed:
        status = "fail"
        note = "A related comparison failed. Inspect the matching assertion."
    elif group in ("abstract", "model"):
        status = "inapplicable"
        note = (
            "Abstract supertype."
            if group == "abstract"
            else "Static model support node."
        )
    elif group == "property" and name == "EnumStrings":
        status = "inapplicable"
        note = "This EnumStrings declaration describes the published DataType. Live labels are tested on the event instance."
    elif group == "other":
        status = "ambiguous"
    elif key == "i=2198:UNAVAILABLE":
        status = "ambiguous"
        note = "§8.4.2 maps UNAVAILABLE to Bad_NotConnected. This exercises quality without sending enum index 1."
    elif verified:
        status = "pass"
        if group in (*CLASSES, "subclass", "unit", "structure") and not meaningful:
            note = (
                note
                or "Mapping confirmed. No independently matched available observation."
            )
    elif any(c["status"] in ("skip", "skipped") for c in records):
        status = "skipped"
    else:
        status = "unverified"
        if group == "encoding" and name != "Default Binary":
            note = "This client exercises UA Binary. The encoding remains in the model inventory."
        elif not note:
            note = "No complete live comparison of this mapping."

    instantiated = confirmed or any(
        c["check"]
        in ("HasTypeDefinition", "HasMTClassType", "HasMTSubClassType", "DataType")
        or (c["check"] == "Value" and group not in ("enum", "enumValue"))
        or c["check"].endswith(" declaration")
        for c in passed
    )
    return {
        "key": key,
        "name": name,
        "group": group,
        "status": status,
        "published": published,
        # Static support is the whole contract only for non-instance nodes.
        # A published class alone says nothing about the binding's resolver.
        "implemented": confirmed or (published and status == "inapplicable"),
        "instantiated": instantiated,
        "meaningful": meaningful,
        "verified": verified,
        "subscription": subscription,
        "event": event,
        "checks": indices,
        "note": note,
    }


def aggregate(rows):
    return {
        "total": len(rows),
        **{key: sum(r[key] for r in rows) for key in DIMENSIONS},
    }


def applicable(rule, c, evidence):
    """Narrow checks shared between roles, especially broad BrowseName comparisons."""
    ident = instance(c)
    if rule["targets"] and evidence.keys[ident].isdisjoint(rule["targets"]):
        return False
    key = rule["id"]
    kind = c["kind"]
    if key == "tree":
        return kind in ("component", "device")
    if key == "folders":
        return kind == "folder" and c["subject"] in ("Components", "Compositions")
    if key == "item-link":
        return kind == "item"
    if key == "component-type":
        return kind == "component"
    if key == "reset":
        return isinstance(c["expected"], list) and c["expected"][1] is True
    if key == "rate":
        return bool(c.get("scenario")) and "property" not in c
    if key == "reference":
        return kind in ("component", "item")
    if key == "enum-fallback":
        return "Extended event" in evidence.by_instance[ident]
    if key == "properties":
        return kind in ("component", "device")
    if key == "item-name":
        return kind == "item" and "HasMTComposition" in evidence.by_instance[ident]
    if key == "representation-name":
        return kind == "item" and "Representation" in evidence.by_instance[ident]
    if key == "statistic-name":
        return kind == "item" and "Statistic" in evidence.by_instance[ident]
    if key == "duplicate-name":
        return kind == "item" and "[" in str(c["expected"])
    if key in ("condition-clear", "condition-state"):
        levels = (0,) if key == "condition-clear" else (500, 1000)
        return (
            isinstance(c["expected"], dict) and c["expected"].get("severity") in levels
        )
    if c["check"] == "Value":
        if not c.get("meaningful"):
            return False
        if rule["targets"] and set(c.get("vocabulary", [])).isdisjoint(rule["targets"]):
            return False
    return True


def summarize_rule(rule, evidence):
    indices = sorted(
        i
        for name in rule["checks"]
        for i in evidence.by_check[name]
        if applicable(rule, evidence.checks[i], evidence)
    )
    records = [evidence.checks[i] for i in indices]
    covered = {c["check"] for c in records if c["status"] == "pass"}
    missing = sorted(set(rule["checks"]) - covered)
    note = rule.get("note", "")
    if any(c["status"] == "fail" for c in records):
        status = "fail"
    elif rule.get("disposition") in ("ambiguous", "superseded", "unsupported"):
        status = rule["disposition"]
    elif not covered:
        status = "skipped" if records else "unverified"
    elif missing:
        status = "partial"
        note = (note + " Missing checks: " + ", ".join(missing)).strip()
    else:
        status = "pass"
    return {"id": rule["id"], "status": status, "checks": indices, "note": note}


def controlled_pairs(model, rows, evidence):
    """A shared enum label on one event cannot prove the other event conversions."""
    index = {f"i={node['id']}": node for node in model["nodes"]}
    counts = Counter(total=0, verified=0)
    for row in rows:
        enum = f"i={index[row['key']]['enum']}"
        row["values"] = []
        for field in index[enum]["fields"]:
            key = f"{enum}:{field['name']}"
            indices = sorted(evidence.by_key[key] & evidence.by_key[row["key"]])
            records = [evidence.checks[i] for i in indices]
            counts["total"] += 1
            if any(c["status"] == "fail" for c in records):
                status = "fail"
            elif key == "i=2198:UNAVAILABLE":
                status = "ambiguous"
            elif any(
                c["check"] == "Value" and c["status"] == "pass" and observation(c)
                for c in records
            ):
                status = "pass"
                counts["verified"] += 1
            else:
                status = "unverified"
            row["values"].append({"key": key, "status": status, "checks": indices})
    return dict(counts)


def summarize(model, checks):
    evidence = Evidence(model, checks)
    rows = [summarize_row(evidence, *entry) for entry in vocabulary(model)]
    groups = defaultdict(list)
    for row in rows:
        groups[row["group"]].append(row)

    rules = [summarize_rule(r, evidence) for r in model["rules"]]
    conformance = []
    for unit in model["conformance"]:
        selected = [
            r
            for r, spec in zip(rules, model["rules"], strict=True)
            if spec["unit"] == unit["id"]
        ]
        statuses = {r["status"] for r in selected}
        status = (
            "fail"
            if "fail" in statuses
            else next(iter(statuses))
            if len(statuses) == 1
            else "partial"
        )
        conformance.append(
            {"id": unit["id"], "status": status, "rules": [r["id"] for r in selected]}
        )
    controlled = {
        f"i={n['enum']}" for n in model["nodes"] if n["group"] == "controlled"
    }
    return {
        "rows": rows,
        "rules": rules,
        "conformance": conformance,
        "controlledPairs": controlled_pairs(model, groups["controlled"], evidence),
        "assertions": sorted({c["check"] for c in checks if c["status"] == "pass"}),
        "controlledValues": aggregate(
            [r for r in groups["enumValue"] if r["key"].partition(":")[0] in controlled]
        ),
        "groups": {key: aggregate(values) for key, values in groups.items()},
        "classes": aggregate([r for r in rows if r["group"] in CLASSES]),
    }


def floor(model, summary):
    """Preserve exact keys. Gaining an unrelated test cannot hide a lost mapping."""

    def digest(value):
        return sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()

    rows = summary["rows"]
    return {
        "digest": {
            "NodeSet": model["sha256"],
            "native": digest(model["native"]),
            "units": digest(model["units"]),
            "requirements": digest(model["rules"]),
            "conformance": digest(model["conformance"]),
        },
        "assertions": summary["assertions"],
        "controlledPairs": sorted(
            f"{r['key']}/{pair['key']}"
            for r in rows
            for pair in r.get("values", [])
            if pair["status"] == "pass"
        ),
        "published": sorted(r["key"] for r in rows if r["published"]),
        "implemented": sorted(r["key"] for r in rows if r["implemented"]),
        **{
            phase: sorted(r["key"] for r in rows if r[phase])
            for phase in (
                "instantiated",
                "verified",
                "meaningful",
                "event",
                "subscription",
            )
        },
        "completeRules": sorted(
            r["id"] for r in summary["rules"] if r["status"] == "pass"
        ),
        "rules": sorted(
            r["id"] for r in summary["rules"] if r["checks"] and r["status"] != "fail"
        ),
    }


def regressions(required, current):
    for key, old in required["digest"].items():
        if current["digest"][key] != old:
            yield f"{key} changed. Review the affected definitions and tests."
    for phase in sorted(required.keys() - {"digest"}):
        missing = set(required[phase]) - set(current[phase])
        if missing:
            yield f"Lost {phase}: {', '.join(sorted(missing))}"


def load_checks(paths):
    checks = []
    for path in paths:
        files = sorted(path.glob("*checks.json")) if path.is_dir() else [path]
        if not files:
            raise ValueError(f"No capture files in {path}")
        for file in files:
            records = json.loads(file.read_text())
            if (
                not isinstance(records, list)
                or not records
                or "check" not in records[0]
            ):
                raise ValueError(f"Expected nonempty UA check array in {file}")
            source = file.with_name(
                file.name.removesuffix("checks.json") + "capture.json"
            )
            if source.is_file():
                capture = json.loads(source.read_text())
                if not capture.get("complete", True):
                    raise ValueError(f"Incomplete source capture: {source}")
                for record in records:
                    record.setdefault("phase", capture["scenario"])
                    record.setdefault("host", capture["host"])
            checks.extend(records)
    return checks


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "capture",
        type=Path,
        nargs="+",
        help="UA results directory or *checks.json file",
    )
    parser.add_argument("--floor", type=Path, default=FLOOR)
    parser.add_argument(
        "--write-floor",
        action="store_true",
        help="Record the current passing coverage for review.",
    )
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    model = catalog.build()
    checks = load_checks(args.capture)
    summary = summarize(model, checks)
    actual = floor(model, summary)
    print("DataItem classes:", summary["classes"])
    print("Mapping requirements:", dict(Counter(r["status"] for r in summary["rules"])))
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(summary, separators=(",", ":")) + "\n")
    failed = [c for c in checks if c["status"] == "fail"]
    if failed:
        raise SystemExit(
            f"{len(failed)} failed comparisons. First failure: {failed[0]}"
        )
    if args.write_floor:
        args.floor.write_text(json.dumps(actual, indent=2) + "\n")
    else:
        errors = list(regressions(json.loads(args.floor.read_text()), actual))
        if errors:
            raise SystemExit("\n".join(errors))
        print("No lost coverage or unreviewed vocabulary changes.")


if __name__ == "__main__":
    main()
