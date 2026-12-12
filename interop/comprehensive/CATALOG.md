# Reading the coverage catalog

Use the catalog to inspect the published OPC UA model without starting a
server. After a [simulation run](README.md#run-the-simulation), compare its
OPC UA results with that inventory to see which mappings the run exercised.

## Reproduce the inventory

Run these commands from the repository root with Python 3.11 or later. They use the standard library.

```sh
python3 interop/comprehensive/catalog.py --output target/companion-catalog.json
(cd interop/comprehensive && python3 -m unittest test_catalog test_coverage_report)
```

[The extractor](catalog.py) reads the [bundled NodeSet](../../mtconnect-opc-ua/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml),
the curated tables and the source index. It never loads binding code or
generated Java constants. The JSON includes the NodeSet's copyright notice
and license.

| Source | Scope |
| --- | --- |
| [OPC 30070-1 release 2.00 and errata](https://opcfoundation.org/developer-tools/documents/view/211) | The text supplies mapping rules and the Table 310 server conformance units. Errata 2.00.01 withdraws the native-code branch interpretation. |
| [Amendment 1](https://opcfoundation.org/developer-tools/documents/view/210) | Replaces the condition requirements in §§8.4.6 and 9.4. Each activation has its own ConditionId. |
| [NodeSet XML](https://github.com/OPCFoundation/UA-Nodeset/tree/latest/MTConnect) | The bundled 2.00.01 XML supplies the identifiers, qualified names, references, inheritance, modelling rules, enumerations, encodings and structure layout. The downloaded XML matches after normalizing line endings and final newlines. None of the 237 numeric IDs in the separate local NodeIds CSV match a node in this XML. |
| [Native standards](https://docs.mtconnect.org/) and [schemas](https://schemas.mtconnect.org/) | The companion references MTConnect 1.4. The text describes valid contexts. The XML schema alone does not enforce every type, subtype and unit combination. |
| [Native model](https://model.mtconnect.org/) | The 2.7 and 2.8 normative SysML XMI files identify later vocabulary and changes. New native tokens do not automatically extend the companion. |

[requirements.psv](requirements.psv) links each selected mapping requirement
to its primary source, test names and optional NodeId targets. An explicit
disposition preserves unresolved cases even when a diagnostic check passes.

[units.tsv](units.tsv) records fields from Tables 10 and 11. The extractor
packs ASCII UN/CEFACT codes into numeric identifiers. It counts
`VOLT_AMPERE_REACTIVE` with the prescribed ID −1 and reports the unitless
`COUNT` separately. `MILLIMETER` and `MILLIMETER_3D` share the MMT code but
have different display fields.

## Check against the original publications

This optional audit requires Poppler's `pdftotext` and local copies of the
publications. [sources.json](sources.json) records the exact filenames,
SHA-256 hashes, table locations and native token lists. Keep downloads
outside the checkout. Point `spec` below at a directory containing the
following files.

* Place the three OPC 30070 PDFs, `Opc.Ua.MTConnect.NodeSet2.xml` and
  `Opc.Ua.MTConnect.NodeIds.csv` directly in that directory.
* Place `MTConnectDevices_1.4.xsd` under `Native MTConnect/XML schemas/1.4/`.
* Place one normative model XML file in each of
  `Native MTConnect/Normative SysML XMI/2.7/` and
  `Native MTConnect/Normative SysML XMI/2.8/`.

The audit selects the MTConnect UML model within each XMI file. Definition
lookup prefers the amended table for each exact type name. Printed page
numbers exclude front matter. The `pdfPage` field includes it.

```sh
spec="$HOME/Documents/MTConnect OPC UA"
python3 interop/comprehensive/catalog_sources.py --spec-dir "$spec"
python3 interop/comprehensive/catalog.py --citations |
  python3 interop/comprehensive/check_citations.py --spec-dir "$spec"
python3 interop/comprehensive/catalog_sources.py --compare-xmi \
  "$spec/Native MTConnect/Normative SysML XMI/2.8/MTConnectSysMLModel_V2.8.xml"
```

Pass a newer model to `--compare-xmi` to list added and removed enumeration
literals. Differences from the recorded 2.8 vocabulary cause a nonzero exit.
For a deliberate source update, run `catalog_sources.py` with
`--spec-dir "$spec" --write` to replace `sources.json`. Review the diff for
new types, enumeration values and native combinations that need mapping
decisions or tests.

## Published definitions

A walk up inverse HasSubtype edges assigns each concrete class to its closest published family. For each type, the extractor overlays derived declarations on inherited declarations by qualified BrowseName. For example, MTDeviceType strengthens the optional component Name property to mandatory. Nested declarations retain their own owner and reference.

The catalog contains 578 published nodes, including 277 types and 219 modelling-rule declarations. It adds one coverage row per enum literal and unit token. The 25 enums have 102 literals. Eighteen of those enums supply the controlled event classes through a shared EnumStrings reference.

The catalog distinguishes 113 concrete data item classes, 70 subclasses and
31 mapped units. Class counts include 41 sample, 33 controlled event, 7 numeric
event, 24 string event and 7 condition classes, plus one extra message class.

The duplicate message class stays visible. Section 8.3.3 selects MessageClassType at i=2403 for MESSAGE. The extra MTMessageClassType at i=2427 has no independent native token. Table 82 also names CuttingToolClassType without a corresponding XML node, so the catalog tracks it as a textual discrepancy.

ClockTimeClassType at i=2279 is structurally reachable. Native 1.4 Part 2 p. 72 requires ISO time text while Table 92 puts this class under samples. A modern CLOCK_TIME event proves the reference and the event string conversion only.

The subclass notes explain absent native pairings and published spelling variants. For example, §9.11.22 Table 254 matches JOG in the native 1.4 PATH_FEEDRATE_OVERRIDE definition on p. 88. The 1.4 text also describes USEABLE on p. 74 despite its omission from that schema. See [the semantic decisions](DECISIONS.md) for the other conflicts.

## Reading a run

[coverage_report.py](coverage_report.py) joins assertions to vocabulary keys. `i=2149` refers to a companion numeric ID, `i=2198:AVAILABLE` to one exact label, and `unit:CELSIUS` to an engineering unit token. These keys are relative to the model URI. They are independent of runtime namespace indexes. Every row and rule links to zero-based positions in that run's assertion array.

| Field | Evidence |
| --- | --- |
| Declared | Membership in the published inventory or curated mapping table. |
| Published | A successful live comparison of the static node or enum fields. Engineering unit mappings have no dedicated model nodes. |
| Implemented | A positive live comparison demonstrates mapping support. Static publication counts alone only for abstract types and static support nodes with no applicable instance check. An empty result means support was not established. A related failure removes verification credit even if one positive example demonstrated support. |
| Instantiated | A matching live declaration, reference, type or use of the mapping. Abstract types and static support nodes have no direct instance requirement here. |
| Meaningful | A matched available observation, typed metadata value, event field or data change. A bad communication status alone cannot establish this. |
| Verified | The relevant comparison passed and no associated comparison failed. Classes require the class link, subclasses the subclass link, units both the property and its declaration, and structures an available decoded value with the right DataType and binary encoding. A class link can pass before any available value arrives. |
| Subscription and event | Successful tagged comparisons from the respective delivery mechanisms. A recovery notification can prove delivery even if it carries a bad status. |

The controlled-event rollup counts both distinct enum literals and individual class/label combinations. A label on one class cannot prove its conversion on a second class. The denominator includes Availability.UNAVAILABLE. Section 8.4.2 calls for a bad status, so this case provides quality evidence without demonstrating numeric index 1.

A rule passes when every named check has passing evidence in scope. A missing check produces partial coverage, and a failed comparison overrides positive evidence. The conformance matrix groups the selected rules by Table 310 unit. Its results concern the exercised requirements and scenarios. They do not constitute product certification. The inventory and condition refresh include separately marked gateway or UA policies. The suite records native schema results separately from controlled fixture checks.

## Detect regressions

Use the complete output directory of [suite.py](suite.py). Keep one host
and model revision per report. You can pass individual UA check arrays,
but a partial run normally fails the comparison with the full suite's
[coverage thresholds](coverage-floor.json).

```sh
capture=interop/comprehensive/target/review
python3 interop/comprehensive/coverage_report.py "$capture" --output target/coverage.json
```

The command fails on any failed assertion, unknown vocabulary key or changed
catalog fingerprint. It also checks for missing comparison names, mappings,
controlled class/label pairs and rules recorded in the baseline. A higher
total cannot compensate for a missing case.

A new check can pass before it appears in the baseline. Until you update
the baseline, removing that check may go undetected. Review additions
after changing the mapping or extending the suite.

To review a new baseline after an intentional change, write a separate file
and compare it with the committed one. **Without `--floor`, `--write-floor`
overwrites the tracked file.**

```sh
mkdir -p target
python3 interop/comprehensive/coverage_report.py "$capture" \
  --write-floor --floor target/proposed-coverage.json
diff -u interop/comprehensive/coverage-floor.json target/proposed-coverage.json
```
