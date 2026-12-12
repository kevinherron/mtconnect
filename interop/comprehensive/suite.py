# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Exercise an isolated Compose project against a private standalone or Ignition host."""

import argparse
import asyncio
import json
import platform
import subprocess
from datetime import UTC, datetime
from pathlib import Path
from urllib.parse import urlsplit

import behavior
import catalog
import coverage_report
from controlled import source
from cpp_transitions import own_container
from lab import gateway
from report import digests
from simulation import CONTROL_PORT, endpoints

HERE = Path(__file__).resolve().parent


def run(*args):
    print("+", *args, flush=True)
    subprocess.run(args, cwd=HERE, check=True)


def stations(project, output, endpoint, host, no_xsd):
    """Run the same native and UA comparisons against either host."""
    agents = endpoints()
    run("uv", "run", "prepare.py", "--endpoint", endpoint)
    run(
        "python3",
        "native.py",
        "--exercise",
        "--output",
        output,
        *(["--no-xsd"] if no_xsd else []),
    )
    options = ["--endpoint", endpoint, "--output", output, "--host", host]
    sources = [
        arg for name, url in agents.items() for arg in ("--agent", f"{name}={url}")
    ]
    run("uv", "run", "verify.py", *options, *sources)
    run("uv", "run", "enum_sweep.py", *options)
    run("uv", "run", "subscriptions.py", *options, "--project", project)
    run("uv", "run", "cpp_transitions.py", *options, "--project", project)


def ignition_coverage(output):
    """Require the standalone coverage floor except for host-specific operations."""
    checks = coverage_report.load_checks([output])
    phases = {
        "controlled HTTP",
        "snapshot",
        "enum-sweep",
        "subscriptions",
        "cpp-transitions",
    }
    sources = {(c["host"], c["phase"]) for c in checks}
    if sources != {("ignition", phase) for phase in phases}:
        raise ValueError(f"Expected all five Ignition captures, got {sources}")
    for record in checks:
        if record["status"] != "pass":
            raise ValueError(f"Incomplete or failed Ignition comparison: {record}")
    model = catalog.build()
    summary = coverage_report.summarize(model, checks)
    (output / "coverage.json").write_text(json.dumps(summary) + "\n")
    print("Ignition DataItem classes:", summary["classes"])
    print("Controlled class/label pairs:", summary["controlledPairs"])
    required = json.loads(coverage_report.FLOOR.read_text())
    for name in (
        "Condition refresh",
        "Reader threads",
        "Retained device graphs",
        "Retained readings",
    ):
        required["assertions"].remove(name)
    for group in ("rules", "completeRules"):
        required[group].remove("condition-refresh")
    # Live condition identity is required. The full rule also demands a refresh replay.
    required["completeRules"].remove("condition-id")
    required["assertions"].append("Peer progress during outage")
    actual = coverage_report.floor(model, summary)
    errors = list(coverage_report.regressions(required, actual))
    if errors:
        raise SystemExit("\n".join(errors))


def full(project, output, cycles, no_xsd, ignition_endpoint=None):
    agents = endpoints()
    for service, url in agents.items():
        own_container(project, service, urlsplit(url).port)
    own_container(project, "adapter", CONTROL_PORT)

    output.mkdir(parents=True, exist_ok=False)
    print("Capture directory", output, flush=True)
    if ignition_endpoint is not None:
        # SimulationIT forwards just these two live loopback listeners to its Gateway.
        with source(False) as machine, source() as peer:
            ports = {
                "mill": urlsplit(machine.url).port,
                "peer": urlsplit(peer.url).port,
            }
            ready = output / "ports.tmp"
            ready.write_text(json.dumps(ports))
            ready.replace(output / "ports.json")
            asyncio.run(
                behavior.exercise(output, cycles, machine, peer, ignition_endpoint)
            )
            stations(project, output, ignition_endpoint, "ignition", no_xsd)
        ignition_coverage(output)
        return

    run("uv", "run", "behavior.py", "--output", output, "--cycles", str(cycles))
    with gateway(agents, output / "server.log") as (endpoint, _):
        stations(project, output, endpoint, "standalone", no_xsd)

    def version(*command):
        return subprocess.check_output(
            command, text=True, stderr=subprocess.STDOUT
        ).splitlines()[0]

    manifest = {
        "completedAt": datetime.now(UTC).isoformat(),
        "python": platform.python_version(),
        "java": version("java", "-version"),
        "uv": version("uv", "--version"),
        "compose": version("docker", "compose", "version"),
        "project": project,
        "xmllint": None if no_xsd else version("xmllint", "--version"),
        "files": digests(output),
    }
    (output / "run.json").write_text(json.dumps(manifest, indent=2))
    run("python3", "coverage_report.py", output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--project",
        required=True,
        help="Private project whose behavior agent may be restarted",
    )
    parser.add_argument(
        "--output", type=Path, required=True, help="New capture directory"
    )
    parser.add_argument("--cycles", type=int, default=4)
    parser.add_argument(
        "--ignition-endpoint",
        help="Gateway provisioned by SimulationIT for this disposable project",
    )
    parser.add_argument(
        "--no-xsd", action="store_true", help="Explicitly skip local schema checks"
    )
    args = parser.parse_args()
    if args.cycles < 2:
        parser.error("Use at least two cycles for a comparable pair of live histograms")
    full(
        args.project,
        args.output.resolve(),
        args.cycles,
        args.no_xsd,
        args.ignition_endpoint,
    )
