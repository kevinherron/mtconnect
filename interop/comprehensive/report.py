"""Bundle one completed local run for offline and loopback review."""

import argparse
import json
from hashlib import sha256
from pathlib import Path

import catalog
from coverage_report import load_checks, summarize

HERE = Path(__file__).resolve().parent
PHASES = {
    "": "snapshot",
    "behavior-": "controlled HTTP",
    "cpp-": "cpp-transitions",
    "enum-": "enum-sweep",
    "subscriptions-": "subscriptions",
}


def read(path):
    return json.loads(path.read_bytes())


def digests(directory):
    """Bind the report to the original phases and the inputs used for scoring."""
    sources = [
        *HERE.glob("*.py"),
        HERE / "NativeClient.java",
        HERE / "compose.yaml",
        HERE / "units.tsv",
        HERE / "requirements.psv",
        HERE / "sources.json",
    ]
    captures = [*directory.rglob("*.xml"), *directory.glob("*.json")]
    return {
        **{
            "source/" + p.name: sha256(p.read_bytes()).hexdigest()
            for p in sorted(sources)
            if not p.name.startswith(("test_", "check_")) and p.name != "report.py"
        },
        **{
            p.relative_to(directory).as_posix(): sha256(p.read_bytes()).hexdigest()
            for p in sorted(captures)
            if p.name != "run.json"
        },
    }


def bundle(directory):
    run = read(directory / "run.json")
    actual = digests(directory)
    expected = run["files"]
    changed = [
        k for k in actual.keys() | expected.keys() if actual.get(k) != expected.get(k)
    ]
    if changed:
        raise ValueError(
            f"Capture or audit inputs changed since this run: {sorted(changed)}"
        )

    model = catalog.build()
    checks, captures = [], {}
    for prefix, label in sorted(PHASES.items()):
        capture = read(directory / (prefix + "capture.json"))
        if capture["host"] != "standalone" or capture["scenario"] != label:
            raise ValueError(f"Expected the private standalone {label} capture")
        if not capture.get("complete", True):
            raise ValueError(f"Incomplete {label} capture")
        if capture.get("nodeSetSha256", model["sha256"]) != model["sha256"]:
            raise ValueError(f"{label} used another NodeSet")
        captures[label] = capture
        for c in load_checks([directory / (prefix + "checks.json")]):
            c["phase"] = label
            checks.append(c)

    native = read(directory / "native.json")
    fixtures = {
        path.relative_to(directory).as_posix(): path.read_bytes().decode()
        for path in sorted(directory.rglob("*.xml"))
    }
    for c in checks + native["checks"]:
        path = c.get("fixture") or c.get("file")
        if path and path not in fixtures:
            raise ValueError(f"Missing fixture {path}")

    summary = summarize(model, checks)
    return {
        "run": run,
        "captures": captures,
        "model": model,
        "summary": summary,
        "checks": checks,
        "native": native,
        "fixtures": fixtures,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--out", type=Path, default=HERE / "target/report.json")
    args = parser.parse_args()
    data = bundle(args.directory)
    encoded = json.dumps(
        data, ensure_ascii=False, separators=(",", ":"), allow_nan=False
    )
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(encoded + "\n", encoding="utf-8")
    print(
        f"{len(data['checks'])} UA comparisons, {len(data['fixtures'])} documents in {args.out}"
    )
