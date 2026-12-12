"""Optional audit of the original downloads. Nothing here is needed to run the lab."""

import argparse
import csv
import json
import re
import subprocess
from hashlib import sha256
from pathlib import Path
from xml.etree import ElementTree as ET

from catalog import HERE, NODESET, parse_model

DEFAULT = Path.home() / "Documents/MTConnect OPC UA"
INDEX = HERE / "sources.json"


def enum_tokens(xmi):
    """Read only the MTConnect UML model. Ignore MagicDraw's own enumerations."""
    model = ET.parse(xmi).find("{*}Model")
    if model is None or model.get("name") != "MTConnect":
        raise ValueError("Missing MTConnect model in " + str(xmi))
    vocab = {}
    for element in model.iter("packagedElement"):
        literals = element.findall("ownedLiteral")
        if not literals:
            continue
        name = element.attrib["name"]
        if name in vocab:
            raise ValueError(f"Ambiguous enumeration {name} in {xmi}")
        vocab[name] = sorted(literal.attrib["name"] for literal in literals)
    return vocab


def compare_vocab(previous, current):
    changes = {}
    for name in sorted(previous.keys() | current.keys()):
        before, after = set(previous.get(name, [])), set(current.get(name, []))
        if before != after:
            changes[name] = {
                "added": sorted(after - before),
                "removed": sorted(before - after),
            }
    return changes


def schema_tokens(schema):
    root = ET.parse(schema)
    names = (
        "DataItemEnumTypeEnum",
        "DataItemSubEnumTypeEnum",
        "UnitsTypeEnum",
        "CompositionEnumTypeEnum",
    )
    tokens = {}
    for name in names:
        definition = root.find(f"{{*}}simpleType[@name='{name}']")
        tokens[name] = sorted(
            {v.attrib["value"] for v in definition.findall(".//{*}enumeration")}
        )
    return tokens


def normalize(xml):
    return xml.replace(b"\r\n", b"\n").rstrip(b"\n")


def tables(spec, model):
    """Match definition tables by exact type name, preferring the amended versions."""
    names = {n["name"] for n in model["nodes"] if n["kind"].endswith("Type")}
    result = {}
    for doc, pattern, offset in (
        ("amend", "OPC *Amendment*.pdf", 8),
        ("base", "OPC 30070-1 *.pdf", 21),
    ):
        (pdf,) = spec.glob(pattern)
        pages = (
            subprocess.check_output(["pdftotext", "-layout", "-enc", "UTF-8", pdf, "-"])
            .decode()
            .split("\f")
        )
        for page, text in enumerate(pages[offset:], 1):
            for number, name in re.findall(
                r"(?m)^ *Table (\d+): +«?(\w+)»? +(?:Definition|Enumeration|DataType)\b",
                text,
            ):
                if name in names:
                    result.setdefault(name, [doc, page, int(number)])
    missing = names - result.keys()
    if missing:
        raise ValueError("Missing definition tables: " + ", ".join(sorted(missing)))
    return result


def extract(spec):
    docs = spec / "Native MTConnect"
    schema = docs / "XML schemas/1.4/MTConnectDevices_1.4.xsd"
    models = docs / "Normative SysML XMI"
    (previous,) = models.glob("2.7/*.xml")
    (latest,) = models.glob("2.8/*.xml")
    nodeset = spec / "Opc.Ua.MTConnect.NodeSet2.xml"
    ids = spec / "Opc.Ua.MTConnect.NodeIds.csv"
    xml = nodeset.read_bytes()
    if normalize(xml) != normalize(NODESET.read_bytes()):
        raise ValueError("The local and bundled NodeSets differ beyond line endings.")
    model = parse_model(xml)
    published = {n["id"]: n["name"] for n in model["nodes"]}
    with ids.open(encoding="utf-8-sig") as f:
        rows = [(int(number), label) for label, number, kind in csv.reader(f)]

    enums = enum_tokens(latest)
    return {
        "sha256": {
            f.name: sha256(f.read_bytes()).hexdigest()
            for f in (
                schema,
                previous,
                latest,
                nodeset,
                ids,
                *spec.glob("OPC 30070*.pdf"),
            )
        },
        "csv": {
            "rows": len(rows),
            "matchingIds": sum(i in published for i, name in rows),
            "matchingPairs": sum(published.get(i) == name for i, name in rows),
        },
        "tables": tables(spec, model),
        "native": {
            "xsd1.4": schema_tokens(schema),
            "xmi2.8": enums,
            "changesSince2.7": compare_vocab(enum_tokens(previous), enums),
        },
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--spec-dir", type=Path, default=DEFAULT)
    parser.add_argument(
        "--write", action="store_true", help="Replace sources.json for review."
    )
    parser.add_argument(
        "--compare-xmi", type=Path, help="Fail on any changed native enumeration."
    )
    args = parser.parse_args()

    if args.compare_xmi:
        changes = compare_vocab(
            json.loads(INDEX.read_text())["native"]["xmi2.8"],
            enum_tokens(args.compare_xmi),
        )
        if changes:
            print(json.dumps(changes, indent=2))
            raise SystemExit(
                "Native vocabulary changed. Review the new tokens and scenarios."
            )
        print("Native enumeration names and tokens match.")
        return

    index = extract(args.spec_dir)
    # Keep each factual list on one line for reviewing changes by enum or BrowseName.
    lines = json.dumps(index, indent=2, sort_keys=True)
    lines = re.sub(r"\[[^\[\]]*\]", lambda m: json.dumps(json.loads(m[0])), lines)
    if args.write:
        INDEX.write_text(lines + "\n")
    elif json.loads(INDEX.read_text()) != index:
        raise SystemExit(
            "Source inventory changed. Inspect catalog_sources.py --write output."
        )
    print(
        f"Verified {len(index['tables'])} type tables, {len(index['native']['xmi2.8'])} native enumerations."
    )


if __name__ == "__main__":
    main()
