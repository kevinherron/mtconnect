"""Operate the pinned Swing client on the private verification desktop."""

import argparse
import json
import subprocess
from pathlib import Path

HERE = Path(__file__).resolve().parent
TREE = "addressSpaceTree"
ROOT = ["Root", "Objects", "MTConnectDevices"]


def ui(tool, *args):
    return subprocess.check_output(
        [str(HERE / "desktop"), tool, *args], text=True, timeout=40
    )


def swing(tool, name, **kwargs):
    return json.loads(ui(tool, json.dumps({"query": {"name": name}, **kwargs})))


def perform(name, action="click", **kwargs):
    swing("perform", name, action=action, **kwargs)


def idle():
    ui("call", "nova_idle", "wait:=true")
    ui("settle")


def connect(url):
    perform("addServerButton")
    perform("serverUrlField", "type", text=url)
    perform("getEndpointsButton")
    idle()
    table = swing("read", "endpointTable")
    policy = table["columns"].index("Policy")
    choices = [
        i for i, row in enumerate(table["rows"]) if str(row[policy]).startswith("None")
    ]
    if len(choices) != 1:
        raise RuntimeError(
            f"Expected one anonymous development endpoint, got {table['rows']}"
        )
    perform("endpointTable", "select", row=choices[0], column="Mode")
    perform("okButton")
    idle()
    print(swing("read", "connectionStatus")["value"])


def select(path):
    parts = ROOT + path.split("/")
    for depth in range(1, len(parts)):
        parent = parts[:depth]
        if not swing("read", TREE, path=parent)["expanded"]:
            perform(TREE, "select", path=parent)
            idle()
            perform(TREE, "double_click", path=parent)
            idle()
    perform(TREE, "select", path=parts)
    idle()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--connect", metavar="ENDPOINT")
    parser.add_argument("--inspect", metavar="PATH")
    parser.add_argument("--watch", metavar="PATH", action="append", default=[])
    parser.add_argument("--shot", type=Path)
    args = parser.parse_args()
    if args.connect:
        connect(args.connect)
    for item in args.watch:
        select(item)
        perform("addToSubscriptionButton")
        idle()
    if args.inspect:
        select(args.inspect)
        perform("workArea", "select", item="Attributes & References")
    if args.shot:
        idle()
        ui("shot", "--out", str(args.shot.resolve()))


if __name__ == "__main__":
    main()
