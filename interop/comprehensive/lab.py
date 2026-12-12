"""Start a private standalone server for the simulator or the fault suite."""

import argparse
import json
import socket
import subprocess
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

from simulation import endpoints

ROOT = Path(__file__).resolve().parents[2]
JAR = ROOT / "mtconnect-server/target/mtconnect-server.jar"


@contextmanager
def gateway(agents, log, port=0, address="127.0.0.1", jar=JAR):
    if not jar.is_file():
        raise FileNotFoundError(f"{jar} missing. Run mvn verify first.")
    with socket.socket() as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((address, port))
        port = sock.getsockname()[1]

    config = {
        "bind-address": address,
        "bind-port": port,
        "endpoint-hostnames": ["localhost", "host.docker.internal"],
        "security-policies": ["None"],
        "agents": [
            {"id": key, "url": url + "/", "interval": "100ms", "timeout": "3s"}
            for key, url in agents.items()
        ],
    }
    log.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="mtc-") as data, log.open("w") as stream:
        (Path(data) / "server.conf").write_text(json.dumps(config))
        process = subprocess.Popen(
            ["java", "-Xmx512m", "-jar", str(jar), data],
            stdout=stream,
            stderr=subprocess.STDOUT,
        )
        try:
            deadline = time.monotonic() + 40
            while process.poll() is None and time.monotonic() < deadline:
                try:
                    with socket.create_connection((address, port), timeout=1):
                        break
                except OSError:
                    time.sleep(0.1)
            else:
                raise RuntimeError(f"Server startup failed, see {log}")
            yield f"opc.tcp://{address}:{port}/mtconnect", process
        finally:
            process.terminate()
            try:
                process.wait(15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=26484)
    parser.add_argument("--address", default="127.0.0.1")
    parser.add_argument("--jar", type=Path, default=JAR)
    parser.add_argument("--log", type=Path, default=Path("target/server.log"))
    args = parser.parse_args()
    try:
        with gateway(endpoints(), args.log, args.port, args.address, args.jar) as (
            endpoint,
            process,
        ):
            print(endpoint, flush=True)
            raise SystemExit(process.wait())
    except KeyboardInterrupt:
        pass
