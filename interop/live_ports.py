"""Loopback ports shared by the two live-agent verifiers and interop/compose.yaml."""

import os

AGENTS = {
    name: int(os.getenv(f"MTC_{name.upper()}_PORT", default))
    for name, default in (("cpp", 15000), ("dotnet", 15001), ("legacy", 15002))
}
