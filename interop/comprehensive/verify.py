# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Audit a stationary native snapshot against a live UA host. Read-only on both sides."""

import argparse
import asyncio
import json
import os
import struct
from collections import Counter, defaultdict
from datetime import UTC, datetime
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import urlopen
from xml.etree import ElementTree as ET

from asyncua import Client, ua

import catalog
from expectations import (
    ASSET_ATTRIBUTES,
    ASSET_TYPES,
    INSTANCES,
    AssetInstance,
    Instance,
    Vocabulary,
    asset_attributes,
    decode,
    entries,
    expected_value,
    graph,
    instant,
    local,
    metadata,
    observations,
    pascal,
    segment,
    unavailable,
    uri,
)
from wire import Wire, render

DEFAULT_ENDPOINT = "opc.tcp://127.0.0.1:26484/mtconnect"
ATTRIBUTES = ("NodeClass", "BrowseName", "DisplayName", "Description")
VARIABLE = ("DataType", "ValueRank", "AccessLevel", "UserAccessLevel", "Value")
RELATIONSHIPS = (
    "Organizes",
    "HasComponent",
    "HasNotifier",
    "HasEventSource",
    "HasCondition",
    "HasMTSource",
    "HasMTComposition",
    "HasMTReference",
)
# OPC UA Part 8 declarations inherited from standard types, plus inventory.
EXTRA_PROPERTIES = {
    "EngineeringUnits": ("EUInformation", -1),
    "EURange": ("Range", -1),
    "EnumStrings": ("LocalizedText", 1),
    "EnumValues": ("EnumValueType", 1),
    "Units": ("String", -1),
    "MTConnectVersion": ("String", -1),
    "Model": ("String", -1),
    "RawRepresentation": ("String", -1),
    "AssetId": ("String", -1),
    "AssetType": ("String", -1),
    "Timestamp": ("DateTime", -1),
    **{name: (dtype, -1) for name, dtype in ASSET_ATTRIBUTES.items()},
}
EXTENSIONS = {
    "agent": {
        "Connected",
        "SchemaVersion",
        "InstanceId",
        "NextSequence",
        "LastContact",
        "AssetCount",
    },
    "asset": {"AssetId", "AssetType", "DeviceUuid", "Hash", "Timestamp", "Xml"},
    "item": {"Declaration", "ActiveCodes", "State"},
    "device": {"Declaration"},
    "configuration": {"Xml"},
}


def download(base, operation):
    with urlopen(base.rstrip("/") + "/" + operation, timeout=15) as response:
        body = response.read(32 * 1024 * 1024 + 1)
    if len(body) > 32 * 1024 * 1024:
        raise ValueError("Native response larger than 32 MiB")
    return body


def save(path, data):
    path.write_text(json.dumps(data, separators=(",", ":"), allow_nan=False) + "\n")


def document_identity(probe, agent, body):
    header = probe.find("{*}Header")
    return {
        "id": agent,
        "version": header.get("version"),
        "schema": uri(probe).rsplit(":", 1)[-1],
        "probeSha256": sha256(body).hexdigest(),
        "instanceId": header.get("instanceId"),
    }


def provenance(client, model, scenario, host):
    return {
        "capturedAt": datetime.now(UTC).isoformat(),
        "host": host,
        "scenario": scenario,
        "endpoint": client.server_url.geturl(),
        "modelRevision": model["version"],
        "nodeSetSha256": model["sha256"],
        "agents": [],
    }


def fingerprint(element):
    """Compare qualified XML independently of prefix, attribute order and indentation."""

    def tree(e):
        return [
            e.tag,
            sorted(e.attrib.items()),
            (e.text or "").strip(),
            [[tree(c), (c.tail or "").strip()] for c in e],
        ]

    return sha256(json.dumps(tree(element)).encode()).hexdigest()


class Checks:
    def __init__(self, wire):
        self.wire = wire
        self.records = []

    def compare(
        self, node, check, expected, actual, *, vocabulary=(), skip=False, **context
    ):
        expected, actual = render(expected), render(actual)
        self.records.append(
            {
                "agent": node.agent,
                "device": node.device,
                "subject": node.subject,
                "kind": node.kind,
                "node": node.path
                if node.kind == "model"
                else render(self.wire.instance(node.path)),
                "check": check,
                "expected": expected,
                "actual": actual,
                "status": "skip" if skip else "pass" if expected == actual else "fail",
                **({"vocabulary": list(vocabulary)} if vocabulary else {}),
                **context,
            }
        )

    async def model(self):
        w = self.wire
        published = {w.published(n["id"]): n for n in w.vocabulary.nodes.values()}
        await w.browse(published)
        requests = []
        for ident, spec in published.items():
            requests.extend((ident, key) for key in ("NodeClass", "BrowseName"))
            if spec["kind"].endswith("Type"):
                requests.append((ident, "IsAbstract"))
            if spec["kind"] == "ReferenceType":
                requests.extend((ident, key) for key in ("Symmetric", "InverseName"))
            if spec["kind"] == "DataType" and spec.get("fields"):
                requests.append((ident, "DataTypeDefinition"))
            if spec["id"] in (3632, 3633) or spec["name"] == "EnumStrings":
                requests.append((ident, "Value"))
            if spec["kind"].startswith("Variable"):
                requests.extend((ident, key) for key in ("DataType", "ValueRank"))
        await w.read(requests)
        for ident, spec in published.items():
            key = f"i={spec['id']}"
            node = Instance("", "", "model", key, ident.to_string(), spec["name"], "")
            expected = {
                "NodeClass": spec["kind"],
                "BrowseName": f"{w.mi if spec['ns'] else 0}:{spec['name']}",
            }
            actual = {
                "NodeClass": ua.NodeClass(w.value(ident, "NodeClass") or 0).name,
                "BrowseName": w.value(ident, "BrowseName"),
            }
            if spec["kind"].endswith("Type"):
                expected["IsAbstract"] = spec["abstract"]
                actual["IsAbstract"] = w.value(ident, "IsAbstract")
            if spec["kind"].startswith("Variable"):
                expected.update(
                    DataType=w.resolve(spec["dataType"]), ValueRank=spec["rank"]
                )
                actual.update(
                    DataType=w.value(ident, "DataType"),
                    ValueRank=w.value(ident, "ValueRank"),
                )
            if spec["kind"] == "ReferenceType":
                expected.update(
                    Symmetric=spec["symmetric"], InverseName=spec["inverseName"]
                )
                actual.update(
                    Symmetric=w.value(ident, "Symmetric"),
                    InverseName=w.value(ident, "InverseName"),
                )
            if spec["id"] in (3632, 3633):
                expected["Value"] = (
                    w.vocabulary.nodes[3630]["name"]
                    if spec["id"] == 3632
                    else w.vocabulary.version
                )
                actual["Value"] = w.value(ident)
            if spec["kind"] == "DataType" and spec.get("fields"):
                self.definition(node, ident, spec)
            if spec["name"] == "EnumStrings":
                # The *static* property follows the NodeSet order. In contrast,
                # a live MultiStateDiscrete variable is indexed, including holes.
                labels = [
                    field["name"]
                    for field in w.vocabulary.nodes[spec["owner"]]["fields"]
                ]
                self.compare(
                    node,
                    "Published EnumStrings",
                    labels,
                    w.value(ident),
                    vocabulary=[key],
                )
            self.compare(node, "Published node", expected, actual, vocabulary=[key])
            # Subset comparison allows dynamic references to live instances.
            required = {
                (
                    render(w.resolve(r["ref"])),
                    r["forward"],
                    render(w.resolve(r["target"])),
                )
                for r in spec["refs"]
            }
            present = {
                (render(r.ReferenceTypeId), r.IsForward, render(r.NodeId))
                for r in w.links[ident]
            }
            if required:
                self.compare(
                    node,
                    "Published references",
                    sorted(required),
                    sorted(required & present),
                    vocabulary=[key],
                )

        await self.asset_types()

    async def asset_types(self):
        """Verify project types separately, without assigning companion catalog credit."""
        w = self.wire
        base = w.instance("type/MTAssetType")
        roots = {f"MT{name}Type": base for name in sorted(ASSET_TYPES)}
        roots["MTAssetType"] = w.type_id("BaseObjectType")
        analog = {"MTMeasurementType", "MTToolLifeType"}
        for name in sorted(analog):
            roots[name] = w.type_id("BaseAnalogType")
        types = {name: w.instance("type/" + name) for name in roots}
        await w.browse(types.values())
        await w.read(
            (ident, key)
            for ident in types.values()
            for key in ("NodeClass", "BrowseName")
        )
        for name, ident in types.items():
            node = Instance("", "", "model", name, ident.to_string(), name, "")
            self.compare(
                node,
                "Asset type hierarchy",
                [
                    f"{w.ii}:{name}",
                    "VariableType" if name in analog else "ObjectType",
                    [roots[name]],
                ],
                [
                    w.value(ident, "BrowseName"),
                    ua.NodeClass(w.value(ident, "NodeClass") or 0).name,
                    w.targets(ident, "HasSubtype", False),
                ],
            )

    def definition(self, node, ident, spec):
        w = self.wire
        actual = w.value(ident, "DataTypeDefinition")
        if "value" in spec["fields"][0]:
            fields = (
                [{"name": f.Name, "value": f.Value} for f in actual.Fields]
                if isinstance(actual, ua.EnumDefinition)
                else None
            )
            self.compare(
                node,
                "Enumeration fields",
                spec["fields"],
                fields,
                vocabulary=[node.subject],
            )
        else:
            expected = {
                "encoding": w.published(spec["encodings"]["Default Binary"]),
                "base": w.resolve(spec["parent"]),
                "fields": [
                    dict(f, dataType=w.resolve(f["dataType"])) for f in spec["fields"]
                ],
            }
            structure = None
            if isinstance(actual, ua.StructureDefinition):
                structure = {
                    "encoding": actual.DefaultEncodingId,
                    "base": actual.BaseDataType,
                    "fields": [
                        {
                            "name": f.Name,
                            "dataType": f.DataType,
                            "rank": f.ValueRank,
                            "optional": f.IsOptional,
                        }
                        for f in actual.Fields
                    ],
                }
            self.compare(
                node, "Structure fields", expected, structure, vocabulary=[node.subject]
            )

    def observation(self, node, sources, assets):
        w = self.wire
        ident = w.instance(node.value_path)
        sample = w.data[ident].get("Value")
        if not sources or sample is None:
            self.compare(
                node,
                "Value",
                "native and UA observations",
                "missing native" if not sources else "missing UA",
            )
            return
        obs = max(sources, key=lambda x: int(x.get("sequence", "0")))
        value = w.value(ident)
        excerpt = ET.tostring(obs, encoding="unicode").strip()
        context = {"native": excerpt, "meaningful": not unavailable(obs)}
        self.compare(
            node,
            "SourceTimestamp",
            instant(obs.attrib["timestamp"]),
            sample.SourceTimestamp,
        )
        # Server time belongs to the host clock. Require a usable UTC DateTime,
        # but never impose a clock offset or latency bound on remote hosts.
        server_time = sample.ServerTimestamp
        self.compare(
            node,
            "ServerTimestamp",
            True,
            server_time is not None and server_time.year > 1601,
            note=render(server_time),
        )
        try:
            expected, status, flags = expected_value(node, obs, w.vocabulary, assets)
            if expected is not None:
                variant = (
                    "ExtensionObject"
                    if node.datatype in w.vocabulary.types
                    else (node.datatype or "String")
                )
                self.compare(
                    node, "VariantType", variant, sample.Value.VariantType.name
                )
            base_code = sample.StatusCode.value & 0xFFFF0000
            self.compare(node, "StatusCode", status, ua.StatusCode(base_code).name)
            if unavailable(obs):
                self.compare(
                    node,
                    "Unavailable status",
                    "BadNotConnected",
                    ua.StatusCode(base_code).name,
                )
            self.compare(
                node, "SemanticsChanged", flags, sample.StatusCode.value & 0x4000
            )
            if node.datatype in w.vocabulary.types and expected is not None:
                encoding = w.vocabulary.types[node.datatype]["encodings"][
                    "Default Binary"
                ]
                self.compare(
                    node,
                    "Binary encoding",
                    w.published(encoding),
                    getattr(value, "TypeId", None),
                    vocabulary=[f"i={encoding}"],
                )
                if isinstance(value, ua.ExtensionObject):
                    value = decode(value.Body, node.datatype)
            if (
                node.datatype == "ThreeSpaceSampleDataType"
                and expected is not None
                and len(obs.text.split()) < 3
            ):
                self.compare(
                    node,
                    "Missing coordinate",
                    expected,
                    value,
                    vocabulary=w.vocabulary.keys(node),
                )
            if expected is not None and node.source.get("representation") in (
                "DATA_SET",
                "TABLE",
            ):
                value = entries(ET.fromstring(value))
            if node.definition == "MTConditionType" and not unavailable(obs):
                codes = [
                    x.get("conditionId") or x.get("nativeCode") or x.text
                    for x in sources
                    if local(x) in ("Fault", "Warning")
                ]
                actual = w.value(w.instance(node.prop("ActiveCodes")))
                self.compare(
                    node,
                    "ActiveCodes",
                    sorted(codes),
                    sorted(actual) if isinstance(actual, list) else actual,
                )
            self.compare(
                node,
                "Value",
                expected,
                value,
                vocabulary=w.vocabulary.keys(node, obs),
                **context,
            )
        except (
            ValueError,
            TypeError,
            KeyError,
            IndexError,
            struct.error,
            ET.ParseError,
        ) as error:
            self.compare(
                node, "Value", node.datatype, f"Decode failed: {error}", **context
            )

    def extension(self, node, relation, name, base, namespace):
        """Check derivation and vendor identity without trusting the extension's ID."""
        w = self.wire
        actual = []
        for edge in w.references(w.instance(node.path), relation):
            target = edge.NodeId
            actual.append(
                {
                    "name": edge.BrowseName,
                    "node": target,
                    "kind": edge.NodeClass.name,
                    "parents": w.targets(target, "HasSubtype", False),
                }
            )
        ns = w.namespaces.index(namespace) if namespace in w.namespaces else w.ii
        expected = {
            "name": f"{ns}:{name}",
            "node": w.instance(f"type/{base}/{segment(namespace)}/{segment(name)}"),
            "kind": "ObjectType",
            "parents": [w.type_id(base)],
        }
        self.compare(
            node,
            relation,
            [expected],
            actual,
            note="Local extension derived from " + base,
        )

    def identity(self, node, prefixes):
        w = self.wire
        ident = w.instance(node.path)
        kind = w.value(ident, "NodeClass")
        self.compare(
            node,
            "NodeClass",
            "Variable" if node.datatype else "Object",
            ua.NodeClass(kind or 0).name,
        )
        ns = w.namespaces.index(node.vendor) if node.vendor in w.namespaces else w.mi
        if not node.vendor and (
            node.kind
            in (
                "agent",
                "asset",
                "asset-field",
                "item",
                "component",
                "device",
                "channel",
                "composition",
            )
            or node.path.endswith("/assets")
        ):
            ns = w.ii
        self.compare(
            node, "BrowseName", f"{ns}:{node.label}", w.value(ident, "BrowseName")
        )
        self.compare(node, "DisplayName", node.label, w.value(ident, "DisplayName"))
        self.compare(node, "Description", None, w.value(ident, "Description"))

        type_node = w.vocabulary.types.get(node.definition)
        if isinstance(node, AssetInstance) and node.definition.startswith("MT"):
            self.compare(
                node,
                "HasTypeDefinition",
                [w.instance("type/" + node.definition)],
                w.targets(ident, "HasTypeDefinition"),
            )
        elif node.kind == "component" and (node.vendor or not type_node):
            self.extension(
                node,
                "HasTypeDefinition",
                node.definition,
                "MTComponentType",
                node.vendor,
            )
        else:
            keys = [f"i={type_node['id']}"] if type_node else []
            self.compare(
                node,
                "HasTypeDefinition",
                [w.type_id(node.definition)],
                w.targets(ident, "HasTypeDefinition"),
                vocabulary=keys,
            )
        if node.declaration:
            spec = w.vocabulary.nodes[node.declaration]
            # A declared abstract type can be specialized, as for SensorConfiguration.
            expected_type = w.resolve(spec["typeDefinition"])
            actual_types = w.targets(ident, "HasTypeDefinition")
            owner_link = w.targets(ident, spec["reference"], False)
            matched = [
                expected_type
                if expected_type in w.targets(t, "HasSubtype", False)
                else t
                for t in actual_types
            ]
            expected = {
                "name": f"{w.mi}:{spec['name']}",
                "kind": spec["kind"],
                "type": [expected_type],
                "ownerLinks": 1,
            }
            actual = {
                "name": w.value(ident, "BrowseName"),
                "kind": ua.NodeClass(kind or 0).name,
                "type": matched,
                "ownerLinks": len(owner_link),
            }
            self.compare(
                node,
                "Instance declaration",
                expected,
                actual,
                vocabulary=[f"i={node.declaration}"],
            )
        if node.datatype:
            dtype = w.vocabulary.types.get(node.datatype)
            self.compare(
                node,
                "DataType",
                w.type_id(node.datatype),
                w.value(ident, "DataType"),
                vocabulary=[f"i={dtype['id']}"] if dtype else [],
            )
            array = isinstance(node, AssetInstance) and isinstance(node.expected, list)
            for name, expected in (
                ("ValueRank", 1 if array else -1),
                ("AccessLevel", 1),
                ("UserAccessLevel", 1),
            ):
                self.compare(node, name, expected, w.value(ident, name))
        elif node.kind in ("component", "device", "item"):
            self.compare(node, "EventNotifier", 1, w.value(ident, "EventNotifier"))

        if node.kind == "device" and local(node.source) == "Device":
            availability = [
                w.instance(node.path + "/item/" + segment(item.attrib["id"]))
                for item in node.source.findall(
                    "{*}DataItems/{*}DataItem[@type='AVAILABILITY']"
                )
            ]
            self.compare(
                node,
                "Device availability",
                True,
                bool(availability)
                and set(availability).issubset(w.targets(ident, "HasComponent")),
                vocabulary=[f"i={w.vocabulary.classes['AVAILABILITY']['id']}"],
            )
        if node.kind != "item":
            return
        if node.source.get("units") == "COUNT":
            self.compare(
                node,
                "COUNT units",
                [],
                [
                    p.NodeId
                    for p in w.references(ident, "HasProperty")
                    if p.BrowseName.Name == "EngineeringUnits"
                ],
                vocabulary=["unit:COUNT"],
            )
        if ":" in node.source.get("type") and node.source.get("category") == "EVENT":
            self.compare(
                node, "Extended event", w.type_id("String"), w.value(ident, "DataType")
            )
        for attr, relation, group, suffix in (
            ("type", "HasMTClassType", w.vocabulary.classes, "ClassType"),
            ("subType", "HasMTSubClassType", w.vocabulary.subclasses, "SubClassType"),
        ):
            token = node.source.get(attr)
            entry = group.get(token)
            if entry:
                self.compare(
                    node,
                    relation,
                    [w.published(entry["id"])],
                    w.targets(ident, relation),
                    vocabulary=[
                        f"i={entry['id']}",
                        f"i={w.vocabulary.types[relation]['id']}",
                    ],
                )
            elif token:
                namespace = (
                    prefixes.get(token.partition(":")[0], "") if ":" in token else ""
                )
                self.extension(
                    node,
                    relation,
                    pascal(token) + suffix,
                    "MTDataItem" + suffix,
                    namespace,
                )
            elif w.targets(ident, relation):
                self.compare(node, relation, [], w.targets(ident, relation))

    def relationships(self, node, inverse):
        w = self.wire
        ident = w.instance(node.path)
        for name in RELATIONSHIPS:
            # Scope checks to this registered MTConnect subtree. Ignore host-specific
            # links and unrelated device namespaces, even when attached to a folder.
            def actual(direction, name=name):
                return sorted(
                    render(target)
                    for target in w.targets(ident, name, direction)
                    if target.NamespaceIndex == w.ii
                    or target == ua.NodeId(ua.ObjectIds.Server)
                )

            outgoing = sorted(
                render(w.instance(target)) for target in node.links.get(name, ())
            )
            incoming = sorted(render(n) for n in inverse.get(name, ()))
            observed = {"forward": actual(True), "inverse": actual(False)}
            if (
                name == "HasComponent"
                and isinstance(node, AssetInstance)
                and node.unchecked
            ):
                # Keep checking missing and duplicate edges for all projected fields.
                self.compare(
                    node,
                    "Other asset elements",
                    sorted(node.unchecked),
                    None,
                    skip=True,
                )
                observed["forward"] = [
                    path for path in observed["forward"] if path in outgoing
                ]
            if outgoing or incoming or any(observed.values()):
                entry = w.vocabulary.types.get(name)
                self.compare(
                    node,
                    name,
                    {"forward": outgoing, "inverse": incoming},
                    observed,
                    vocabulary=[f"i={entry['id']}"] if entry else [],
                )

    def properties(self, node, observation):
        w = self.wire
        ident = w.instance(node.path)
        declared = (
            w.vocabulary.declarations(node.definition)
            if node.kind not in ("asset", "asset-field", "folder", "agent")
            else {}
        )
        wanted = metadata(node, w.vocabulary, observation)
        links = w.references(ident, "HasProperty")
        allowed = set(wanted) | declared.keys() | EXTENSIONS.get(node.kind, set())
        if isinstance(node, AssetInstance):
            other = node.source.attrib.keys() - asset_attributes(node)
            if node.kind == "asset":
                other -= {"assetId", "timestamp"}
            if other:
                self.compare(
                    node, "Other asset attributes", sorted(other), None, skip=True
                )
                # Generic attributes have a distinct identity even if their XML
                # local name matches a typed property. Keep checking the latter.
                links = [
                    r
                    for r in links
                    if not str(r.NodeId.Identifier).startswith(
                        node.path + "/attribute/"
                    )
                ]
                allowed.update(key[0].upper() + key[1:] for key in other)
        names = [
            ref.BrowseName.Name for ref in links if ref.NodeId.NamespaceIndex == w.ii
        ]
        if (
            node.kind == "item"
            and node.definition in ("MTSampleType", "MTThreeSpaceSampleType")
            and "EURange" not in wanted
        ):
            self.compare(node, "EURange absent", False, "EURange" in names)
        self.compare(
            node,
            "Unexpected properties",
            [],
            sorted((Counter(names) - Counter(allowed)).elements()),
        )

        required = [
            name
            for name, entry in declared.items()
            if entry.get("rule") == "Mandatory" and entry["reference"] == "HasProperty"
        ]
        if required:
            self.compare(
                node,
                "Mandatory properties",
                sorted(required),
                sorted(set(names).intersection(required)),
            )

        for name, expected in wanted.items():
            target = w.instance(node.prop(name))
            record = declared.get(name)
            keys = []
            if record:
                namespace = w.mi if record["ns"] else 0
                dtype = w.resolve(record["dataType"])
                rank = record["rank"]
                keys.append(f"i={record['id']}")
                if node.declaration:
                    # Some declaration objects repeat properties of the type
                    # under their own IDs (e.g. Description.Manufacturer).
                    nested = [
                        n
                        for n in w.vocabulary.nodes.values()
                        if n.get("owner") == node.declaration
                        and n.get("reference") == "HasProperty"
                        and n["name"] == name
                    ]
                    for child in nested:
                        if (child["dataType"], child["rank"], child["ns"]) != (
                            record["dataType"],
                            record["rank"],
                            record["ns"],
                        ):
                            raise ValueError(
                                f"Incompatible nested declaration {child['id']}"
                            )
                        keys.append(f"i={child['id']}")
                if dtype.NamespaceIndex == w.mi:
                    keys += [f"i={dtype.Identifier}"]
                    for label, number in w.vocabulary.fields(dtype.Identifier).items():
                        if expected == number:
                            keys.append(f"i={dtype.Identifier}:{label}")
            else:
                dt, rank = EXTRA_PROPERTIES[name]
                namespace = (
                    0
                    if name
                    in ("EngineeringUnits", "EURange", "EnumStrings", "EnumValues")
                    else w.ii
                )
                if name == "Units" and node.kind == "item":
                    # Host extension with the same BrowseName as sample Units.
                    namespace = w.mi
                dtype = w.type_id(dt)
            if (
                name == "EngineeringUnits"
                and node.kind == "item"
                and node.source.get("units") in w.vocabulary.units
            ):
                keys.append("unit:" + node.source.get("units"))
            actual = w.value(target)
            if name == "EnumValues" and isinstance(actual, list):
                actual = sorted(render(actual))
            self.compare(
                node, name, expected, actual, vocabulary=keys, property=render(target)
            )
            prop = w.data[target].get("Value")
            expected_shape = {
                "NodeClass": "Variable",
                "BrowseName": f"{namespace}:{name}",
                "DataType": dtype,
                "ValueRank": rank,
                "AccessLevel": 1,
                "UserAccessLevel": 1,
                "HasProperty": [target],
                "inverse": [ident],
                "HasTypeDefinition": [ua.NodeId(ua.ObjectIds.PropertyType)],
                "StatusCode": "Good",
            }
            shape = {
                attr: w.value(target, attr)
                for attr in (
                    "BrowseName",
                    "DataType",
                    "ValueRank",
                    "AccessLevel",
                    "UserAccessLevel",
                )
            }
            shape.update(
                NodeClass=ua.NodeClass(w.value(target, "NodeClass") or 0).name,
                HasProperty=[r.NodeId for r in links if r.BrowseName.Name == name],
                inverse=w.targets(target, "HasProperty", False),
                HasTypeDefinition=w.targets(target, "HasTypeDefinition"),
                StatusCode=prop.StatusCode.name if prop else None,
            )
            if isinstance(node, AssetInstance):
                expected_shape["SourceTimestamp"] = node.timestamp
                shape["SourceTimestamp"] = prop.SourceTimestamp if prop else None
                if expected is None:
                    raw = node.source.attrib[name[0].lower() + name[1:]]
                    expected_shape["StatusCode"] = (
                        "BadDecodingError" if raw.strip() else "BadNoData"
                    )
            self.compare(
                node,
                name + " declaration",
                expected_shape,
                shape,
                vocabulary=keys,
                property=render(target),
            )
        if node.kind in ("item", "device", "asset", "configuration"):
            name = "Xml" if node.kind in ("asset", "configuration") else "Declaration"
            raw = w.value(w.instance(node.prop(name)))
            try:
                actual = fingerprint(ET.fromstring(raw))
            except (TypeError, ET.ParseError):
                actual = "missing or invalid XML"
            self.compare(
                node,
                name,
                fingerprint(node.source),
                actual,
                note="SHA-256 of qualified XML content",
            )

    def asset_value(self, node):
        w = self.wire
        ident = w.instance(node.path)
        value = w.data[ident].get("Value")
        self.compare(
            node,
            "Asset field value",
            [
                node.datatype if node.status == "Good" else "Null",
                node.expected,
                node.status,
                node.timestamp,
            ],
            [
                value.Value.VariantType.name if value and value.Value else None,
                w.value(ident),
                value.StatusCode.name if value else None,
                value.SourceTimestamp if value else None,
            ],
            native=ET.tostring(node.source, encoding="unicode").strip(),
        )

    async def instances(self, nodes, current, prefixes, root):
        w = self.wire
        items = list(nodes.values())
        agent = items[0]
        identities = [w.instance(node.path) for node in items]
        server = ua.NodeId(ua.ObjectIds.Server)
        await w.browse([root, *identities])
        extensions = set()
        properties = set()
        for ident in identities:
            for name in ("HasTypeDefinition", "HasMTClassType", "HasMTSubClassType"):
                extensions.update(
                    n for n in w.targets(ident, name) if n.NamespaceIndex == w.ii
                )
            properties.update(
                n for n in w.targets(ident, "HasProperty") if n.NamespaceIndex == w.ii
            )
        await w.browse([*properties, *extensions])
        requests = []
        for node, ident in zip(items, identities, strict=True):
            fields = VARIABLE if node.datatype else ("EventNotifier",)
            requests.extend((ident, key) for key in ATTRIBUTES + fields)
        requests.extend(
            (p, key)
            for p in properties
            for key in ("NodeClass", "BrowseName") + VARIABLE
        )
        await w.read(requests)
        by_key = observations(current)
        assets = {n.subject: local(n.source) for n in items if n.kind == "asset"}
        inverse = defaultdict(lambda: defaultdict(list))
        inverse[agent.path]["Organizes"].append(w.instance("devices"))
        for node in items:
            for name, paths in node.links.items():
                for path in paths:
                    inverse[path][name].append(w.instance(node.path))
            if node.kind == "device":
                inverse[node.path]["HasNotifier"].append(server)
        agent_id = w.instance(agent.path)
        self.compare(
            agent,
            "Browse root",
            [agent_id],
            [n for n in w.targets(root, "Organizes") if n == agent_id],
        )
        for node in items:
            self.identity(node, prefixes)
            self.relationships(node, inverse[node.path])
            sources = (
                by_key.get((node.device, node.subject), [])
                if node.kind == "item"
                else []
            )
            obs = max(
                sources,
                key=lambda element: int(element.get("sequence", "0")),
                default=None,
            )
            self.properties(node, obs)
            if node.kind == "item":
                self.observation(node, sources, assets)
            elif node.kind == "asset-field" and node.datatype:
                self.asset_value(node)


async def synchronized(wire, agent, instance, sequence, timeout=20):
    """Wait for the mirror's committed sequence watermark, never for a value match."""
    status = f"agent/{segment(agent)}/property/"
    nodes = [
        wire.instance(status + key)
        for key in ("Connected", "InstanceId", "NextSequence")
    ]
    deadline = asyncio.get_running_loop().time() + timeout
    while True:
        await wire.read((node, "Value") for node in nodes)
        connected, current, position = map(wire.value, nodes)
        if (
            connected
            and current == instance
            and position is not None
            and position >= sequence
        ):
            return
        if asyncio.get_running_loop().time() >= deadline:
            raise TimeoutError(
                f"{agent} expected instance {instance} at {sequence}, got {connected}, {current}, {position}"
            )
        await asyncio.sleep(0.1)


async def audit(
    client,
    agents,
    output,
    *,
    host="standalone",
    scenario="snapshot",
    root=None,
    model_uri=None,
    instance_uri=INSTANCES,
):
    output.mkdir(parents=True, exist_ok=True)
    model = catalog.build()
    w = Wire(
        client,
        await client.get_namespace_array(),
        Vocabulary(model),
        model_uri=model_uri,
        instance_uri=instance_uri,
    )
    base = w.root(root)
    capture = provenance(client, model, scenario, host)
    capture.update(
        namespaces=w.namespaces,
        modelUri=w.namespaces[w.mi],
        instanceUri=w.namespaces[w.ii],
        root=render(base),
        complete=False,
    )
    save(output / "capture.json", capture)
    checks = Checks(w)
    await checks.model()
    if not root:
        objects = ua.NodeId(ua.ObjectIds.ObjectsFolder)
        await w.browse([objects])
        checks.compare(
            Instance("", "", "model", "MTConnectDevices", render(base), "", ""),
            "Objects",
            [base],
            [n for n in w.targets(objects, "Organizes") if n == base],
        )
    for agent, address in agents.items():
        if not agent.strip() or not agent.isprintable():
            raise ValueError(f"Invalid agent identity {agent!r}")
        filename = (
            segment(agent)
            if len(segment(agent)) < 180
            else sha256(agent.encode()).hexdigest()
        )
        documents = {}
        for op in ("probe", "current", "assets"):
            raw = await asyncio.to_thread(download, address, op)
            (output / f"{filename}-{op}.xml").write_bytes(raw)
            documents[op] = ET.fromstring(raw)
            if op == "probe":
                prefixes = dict(
                    ns for _, ns in ET.iterparse(BytesIO(raw), events=["start-ns"])
                )
                info = document_identity(documents[op], agent, raw)
                info["fixturePrefix"] = filename
                capture["agents"].append(info)
            elif (
                documents[op].find("{*}Header").get("instanceId") != info["instanceId"]
            ):
                raise RuntimeError(f"{agent} restarted during capture")
        probe, current, assets = documents.values()
        header = current.find("{*}Header")
        sequence = int(header.attrib["nextSequence"])
        nodes = graph(agent, probe, assets, w.vocabulary)
        if not any(n.kind == "item" for n in nodes.values()):
            raise ValueError(f"No native DataItems in {agent}")
        await synchronized(w, agent, int(info["instanceId"]), sequence)
        # The snapshot and inventory readers have separate commit points. Allow
        # bounded convergence of the diagnostic count, then compare all edges,
        # IDs and values once. A stale count still produces a failing assertion.
        count = int(assets.find("{*}Header").get("assetCount", "0"))
        diagnostic = w.instance(f"agent/{segment(agent)}/property/AssetCount")
        async with asyncio.timeout(20):
            deadline = asyncio.get_running_loop().time() + 10
            while True:
                await w.read([(diagnostic, "Value")])
                if (
                    w.value(diagnostic) == count
                    or asyncio.get_running_loop().time() >= deadline
                ):
                    break
                await asyncio.sleep(0.1)
        await checks.instances(nodes, current, prefixes, base)
        source = next(iter(nodes.values()))
        for op in ("probe", "current"):
            vendors = {
                ns
                for _, (_, ns) in ET.iterparse(
                    output / f"{filename}-{op}.xml", events=["start-ns"]
                )
                if ns != uri(documents[op]) and not ns.startswith("http://www.w3.org/")
            }
            if vendors:
                checks.compare(
                    source,
                    "Probe namespaces" if op == "probe" else "Stream namespaces",
                    sorted(vendors),
                    sorted(vendors.intersection(await client.get_namespace_array())),
                )
        checks.compare(
            source,
            "SchemaVersion",
            info["schema"],
            w.value(w.instance(source.prop("SchemaVersion"))),
        )
        checks.compare(
            source,
            "InstanceId",
            int(info["instanceId"]),
            w.value(w.instance(source.prop("InstanceId"))),
        )
        checks.compare(
            source, "AssetCount", count, w.value(w.instance(source.prop("AssetCount")))
        )
        checks.compare(
            source,
            "NextSequence",
            sequence,
            w.value(w.instance(source.prop("NextSequence"))),
            note="Run against a stationary snapshot. New observations during capture invalidate comparisons.",
        )
        save(output / "capture.json", capture)
        save(output / "checks.json", checks.records)
    save(output / "capture.json", dict(capture, complete=True))
    return checks.records


def results(records):
    totals = Counter(row["status"] for row in records)
    print(f"{len(records)} checks: {dict(totals)}")
    for row in [record for record in records if record["status"] == "fail"][:20]:
        print(
            f"{row['node']} {row['check']} expected {row['expected']!r}, got {row['actual']!r}"
        )
    if totals["fail"] or not records:
        raise SystemExit(1)


def agent_url(text):
    key, sep, address = text.partition("=")
    parsed = urlsplit(address)
    if (
        not sep
        or not parsed.hostname
        or parsed.scheme not in ("https", "http")
        or parsed.username is not None
        or parsed.query
        or parsed.fragment
    ):
        raise argparse.ArgumentTypeError("Expected ID=http[s]://host[:port][/base]")
    return key, address


async def run(args):
    if urlsplit(args.endpoint).username is not None:
        raise ValueError(
            "Use --user and --password-env instead of credentials in the endpoint"
        )
    client = Client(args.endpoint, timeout=15)
    client.session_timeout = 120_000
    if args.security:
        await client.set_security_string(args.security)
    if args.user:
        if not args.security or ",SignAndEncrypt," not in args.security:
            raise ValueError(
                "Use --security with SignAndEncrypt for a credentialed session"
            )
        client.set_user(args.user)
        client.set_password(os.environ[args.password_env])
    async with client:
        return await audit(
            client,
            dict(args.agent),
            args.output,
            host=args.host,
            scenario=args.scenario,
            root=args.root,
            model_uri=args.model_uri,
            instance_uri=args.instance_uri,
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--agent", action="append", type=agent_url, required=True, metavar="ID=URL"
    )
    parser.add_argument("--scenario", default="snapshot")
    parser.add_argument("--host", default="standalone")
    parser.add_argument(
        "--root",
        help="NodeId of the folder organizing this agent (nsu=URI or ns=INDEX)",
    )
    parser.add_argument(
        "--model-uri",
        help="Resolve model IDs with this URI (default is the pinned NodeSet URI)",
    )
    parser.add_argument(
        "--instance-uri", default=INSTANCES, help="Resolve instance IDs with this URI"
    )
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT)
    parser.add_argument("--user")
    parser.add_argument("--password-env", default="MTVERIFY_PASSWORD")
    parser.add_argument(
        "--security", help="asyncua Policy,Mode,certificate,key[,server_certificate]"
    )
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    if len(dict(arguments.agent)) != len(arguments.agent):
        parser.error("Duplicate agent identity")
    results(asyncio.run(run(arguments)))
