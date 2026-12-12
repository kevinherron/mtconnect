"""Extract the published companion model independently of Java and the UA host."""

import argparse
import csv
import json
import re
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
from xml.etree import ElementTree as ET

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
NODESET = ROOT / "mtconnect-opc-ua/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml"
LOCAL = "ns=1;i="
GROUPS = {
    "MTSampleClassType": "sample",
    "MTControlledVocabEventClassType": "controlled",
    "MTNumericEventClassType": "numeric",
    "MTStringEventClassType": "string",
    "MTConditionClassType": "condition",
    "MTDataItemSubClassType": "subclass",
    "MTComponentType": "component",
    "MTDataItemClassType": "other",
}
# Reconcile actual native spellings with the published 2.00.01 BrowseNames.
NATIVE = {
    "MTDeviceType": "Device",
    "ResistenceClassType": "RESISTANCE",
    "WorkholdingClassType": "WORKHOLDING_ID",
    "UasbleSubClassType": "USEABLE",
    "JobSubClassType": "JOG",
    "PHClassType": "PH",
}


def native_name(name, group):
    if name in NATIVE:
        return NATIVE[name]
    if group == "component":
        return name.removesuffix("Type")
    stem = name.removesuffix("SubClassType").removesuffix("ClassType")
    return re.sub(r"(?<!^)(?=[A-Z])", "_", stem).upper()


def node_id(raw):
    if not raw.startswith(LOCAL):
        raise ValueError(f"Expected a companion NodeId, got {raw}")
    return int(raw[len(LOCAL) :])


def parse_model(xml):
    root = ET.fromstring(xml)
    model = root.find("{*}Models/{*}Model").attrib
    (uri,) = (e.text for e in root.findall("{*}NamespaceUris/{*}Uri"))
    if model["ModelUri"] != uri:
        raise ValueError("NodeSet namespace table differs from ModelUri")
    aliases = {e.get("Alias"): e.text for e in root.findall("{*}Aliases/{*}Alias")}

    def resolve(label):
        return aliases.get(label, label)

    nodes = {}
    children = defaultdict(list)
    enum_by_property = {}
    for el in root:
        if "NodeId" not in el.attrib:
            continue
        key = el.get("NodeId")
        if key in nodes:
            raise ValueError(f"Duplicate NodeId {key}")
        kind = el.tag.split("}")[1].removeprefix("UA")
        name = el.get("BrowseName")
        ns = int(name.split(":", 1)[0]) if ":" in name else 0
        n = nodes[key] = {
            "id": node_id(key),
            "kind": kind,
            "name": name.partition(":")[2] if ns else name,
            "ns": ns,
            "abstract": el.get("IsAbstract") == "true",
            "group": "",
            "refs": [],
        }
        if kind == "ReferenceType":
            n["symmetric"] = el.get("Symmetric") == "true"
            n["inverseName"] = el.findtext("{*}InverseName")
        if kind in ("Variable", "VariableType"):
            n.update(
                dataType=resolve(el.get("DataType", "i=24")),
                rank=int(el.get("ValueRank", "-1")),
            )
        if (definition := el.find("{*}Definition")) is not None:
            fields = []
            for f in definition.findall("{*}Field"):
                field = {"name": f.get("Name")}
                if "Value" in f.attrib:
                    field["value"] = int(f.get("Value"))
                else:
                    field.update(
                        dataType=resolve(f.get("DataType")),
                        rank=int(f.get("ValueRank", "-1")),
                        optional=f.get("IsOptional") == "true",
                    )
                fields.append(field)
            n["fields"] = fields

        for r in el.findall("{*}References/{*}Reference"):
            rel = r.get("ReferenceType")
            forward = r.get("IsForward") != "false"
            target = resolve(r.text)
            n["refs"].append(
                {"ref": resolve(rel), "forward": forward, "target": target}
            )
            if rel == "HasSubtype" and not forward:
                n["parent"] = target
            if rel == "HasTypeDefinition" and forward:
                n["typeDefinition"] = target
            if rel == "HasModellingRule" and forward:
                n["rule"] = {"i=78": "Mandatory", "i=80": "Optional"}[target]
            if (
                rel in ("HasComponent", "HasProperty", "Organizes")
                and not forward
                and target.startswith(LOCAL)
            ):
                n.update(owner=node_id(target), reference=rel)
                children[target].append(key)
            if rel == "HasProperty" and forward and kind == "DataType":
                enum_by_property[target] = n["id"]

    def ancestors(key):
        seen = set()
        while key in nodes:
            if key in seen:
                raise ValueError(f"Cyclic type hierarchy at {key}")
            seen.add(key)
            yield key
            key = nodes[key].get("parent")

    for key, n in nodes.items():
        for r in n["refs"]:
            target = r["target"]
            if target.startswith(LOCAL) and target not in nodes:
                raise ValueError(f"Broken reference {key} -> {target}")
            if r["ref"] == "i=38" and not r["forward"]:
                nodes[target].setdefault("encodings", {})[n["name"]] = n["id"]
            if (
                r["ref"] == "i=46"
                and r["forward"]
                and target in enum_by_property
                and n["kind"] == "ObjectType"
            ):
                n["enum"] = enum_by_property[target]

        if not n["kind"].endswith("Type"):
            continue

        chain = list(ancestors(key))
        if not n["abstract"]:
            for base in chain[1:]:
                if group := GROUPS.get(nodes[base]["name"]):
                    n["group"] = group
                    if group != "other":
                        n["token"] = native_name(n["name"], group)
                    break

        # A subtype can strengthen an inherited optional declaration, e.g.
        # MTDeviceType.Name. The most specific qualified declaration wins.
        declarations = {}
        for base in reversed(chain):
            for child in children[base]:
                d = nodes[child]
                if "rule" in d:
                    declarations[d["ns"], d["name"]] = d["id"]
        n["declarations"] = sorted(declarations.values())

    return {
        "uri": uri,
        "version": model["Version"],
        "publication": model["PublicationDate"],
        "sha256": sha256(xml).hexdigest(),
        "nodes": sorted(nodes.values(), key=lambda n: n["id"]),
    }


def read_units():
    units = {}
    for line in (HERE / "units.tsv").read_text(encoding="utf-8").splitlines()[1:]:
        printed, name, code, number, display, description = line.split("\t")
        value = int(number) if number else None
        if name in units or (
            code and int.from_bytes(code.encode("ascii"), "big") != value
        ):
            raise ValueError(f"Review the unit {name} ({code}, {number})")
        page = int(printed)
        units[name] = {
            "code": code,
            "id": value,
            "display": display,
            "description": description,
            "citation": citation(
                "base", page, "§8.3.4, Table " + {38: "10", 39: "11"}[page]
            ),
        }
    return units


# Table 310 is on printed p. 201. Branching was optional in the original
# release. The errata changed the semantics without republishing Table 310.
SERVER_UNITS = {
    "base": "Base functionality",
    "availability": "Availability",
    "device": "Device",
    "assets": "AssetChanged and AssetRemoved",
    "message": "Message",
    "condition": "Condition",
    "branches": "Condition branches",
    "vector": "Three-space sample",
    "class": "Class and subclass references",
    "metadata": "MTConnect metadata",
    "units": "Engineering units",
}


def citation(doc, page, ref, lines=None):
    front = {"base": 21, "amend": 8, "errata": 6}
    value = {"doc": doc, "page": page, "pdfPage": page + front[doc], "ref": ref}
    if lines:
        value["lines"] = lines
    return value


def conformance():
    result = []
    for key, title in SERVER_UNITS.items():
        level = "Optional" if key in ("assets", "branches") else "Mandatory"
        item = {
            "id": key,
            "title": title,
            "level": level,
            "citation": citation("base", 201, "§10.2.1, Table 310"),
        }
        if key == "branches":
            item.update(
                disposition="superseded",
                correction=citation("errata", 2, "§2, Mantis 4883"),
            )
        result.append(item)
    return result


def rules(nodes):
    ids = set()
    node_ids = {n["id"] for n in nodes}
    dispositions = {None, "", "ambiguous", "unsupported", "extension", "superseded"}
    with (HERE / "requirements.psv").open(encoding="utf-8") as file:
        for row in csv.DictReader(file, delimiter="|"):
            key = row["id"]
            if not key or key in ids or row["unit"] not in SERVER_UNITS or None in row:
                raise ValueError(f"Invalid or duplicate requirement {row}")
            if row["disposition"] not in dispositions:
                raise ValueError(f"Unknown disposition for {key}: {row['disposition']}")
            ids.add(key)
            entry = {
                "id": key,
                "title": row["title"],
                "unit": row["unit"],
                "citation": citation(
                    row["doc"], int(row["page"]), row["ref"], row["lines"]
                ),
                "checks": row["checks"].split(",") if row["checks"] else [],
                "targets": [],
            }
            if row["targets"]:
                for target in row["targets"].split(","):
                    if int(target) not in node_ids:
                        raise ValueError(
                            f"Unknown requirement target {key} -> {target}"
                        )
                    entry["targets"].append("i=" + target)
            for field in ("disposition", "note"):
                if row[field]:
                    entry[field] = row[field]
            yield entry


def annotate(nodes, index):
    by_id = {n["id"]: n for n in nodes}
    for node in nodes:
        if node["kind"].endswith("Type"):
            doc, page, table = index["tables"][node["name"]]
            node["citation"] = citation(doc, page, f"Table {table}")
            for identifier in node.get("encodings", {}).values():
                by_id[identifier]["citation"] = node["citation"]
        elif node.get("typeDefinition") == "i=69" and node["name"] in index["tables"]:
            doc, page, table = index["tables"][node["name"]]
            node["citation"] = citation(doc, page, f"Table {table}")
        elif 3630 <= node["id"] <= 3638:
            node["citation"] = citation("base", 200, "§10.1, Table 309")

    for node in nodes:
        if (
            "owner" in node
            and "citation" in by_id[node["owner"]]
            and "citation" not in node
        ):
            node["citation"] = by_id[node["owner"]]["citation"]

    for node in nodes:
        if (
            node["group"] == "subclass"
            and node.get("token")
            not in index["native"]["xmi2.8"]["DataItemSubTypeEnum"]
        ):
            node["note"] = (
                "A 1.4 XSD subtype token without a documented pairing in the 1.4 Part 2 "
                "DataItem tables or a matching 2.8 DataItemSubTypeEnum literal."
            )
    by_id[2279]["note"] = (
        "Table 92 is a sample class. Native 1.4 Part 2 p. 72 specifies ISO time text. "
        "The modern event proves the class reference and string conversion only."
    )
    by_id[2518]["note"] = (
        "The description in Table 254 matches JOG in native 1.4 Part 2 p. 88."
    )
    by_id[2427]["note"] = (
        "Duplicate message concept. §8.3.3 selects MessageClassType at i=2403."
    )
    by_id[2604]["note"] = "Published spelling for LENGTH with native subtype USEABLE."
    by_id[2234]["note"] = (
        "The index 3 is unused. NOT_READY and READY have indexes 4 and 5."
    )


def build():
    xml = NODESET.read_bytes()
    model = parse_model(xml)
    index = json.loads((HERE / "sources.json").read_text())
    annotate(model["nodes"], index)
    model.update(
        license=xml.decode("utf-8").split("<!--", 1)[1].split("-->", 1)[0].strip(),
        units=read_units(),
        rules=list(rules(model["nodes"])),
        conformance=conformance(),
        native=index["native"],
        sourceHashes=index["sha256"],
        csv=index["csv"],
    )
    return model


def citations(model):
    entries = (
        model["nodes"]
        + model["rules"]
        + model["conformance"]
        + list(model["units"].values())
    )
    return [n["citation"] for n in entries if "citation" in n]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--output", type=Path, help="Write JSON here instead of stdout."
    )
    parser.add_argument(
        "--citations",
        action="store_true",
        help="Only emit locators for check_citations.py.",
    )
    args = parser.parse_args()
    model = build()
    data = json.dumps(
        citations(model) if args.citations else model, indent=2, ensure_ascii=False
    )
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(data + "\n", encoding="utf-8")
    else:
        print(data)


if __name__ == "__main__":
    main()
