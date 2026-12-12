# /// script
# requires-python = ">=3.11"
# dependencies = ["asyncua==2.2.0"]
# ///
"""Exercise an isolated Compose project and a private standalone host."""

import argparse
import json
import platform
import subprocess
from datetime import UTC, datetime
from pathlib import Path
from urllib.parse import urlsplit

from cpp_transitions import own_container
from lab import gateway
from report import digests
from simulation import CONTROL_PORT, endpoints

HERE = Path(__file__).resolve().parent


def run(*args):
    print("+", *args, flush=True)
    subprocess.run(args, cwd=HERE, check=True)


def full(project, output, cycles, no_xsd):
    agents = endpoints()
    for service, url in agents.items():
        own_container(project, service, urlsplit(url).port)
    own_container(project, "adapter", CONTROL_PORT)

    output.mkdir(parents=True, exist_ok=False)
    print("Capture directory", output, flush=True)
    run("uv", "run", "behavior.py", "--output", output, "--cycles", str(cycles))
    with gateway(agents, output / "server.log") as (endpoint, _):
        run("uv", "run", "prepare.py", "--endpoint", endpoint)
        run(
            "python3",
            "native.py",
            "--exercise",
            "--output",
            output,
            *(["--no-xsd"] if no_xsd else []),
        )
        options = ["--endpoint", endpoint, "--output", output]
        sources = [
            arg for name, url in agents.items() for arg in ("--agent", f"{name}={url}")
        ]
        run("uv", "run", "verify.py", *options, *sources)
        run("uv", "run", "enum_sweep.py", *options)
        run("uv", "run", "subscriptions.py", *options, "--project", project)
        run("uv", "run", "cpp_transitions.py", *options, "--project", project)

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
        "--no-xsd", action="store_true", help="Explicitly skip local schema checks"
    )
    args = parser.parse_args()
    if args.cycles < 2:
        parser.error("Use at least two cycles for a comparable pair of live histograms")
    full(args.project, args.output.resolve(), args.cycles, args.no_xsd)
