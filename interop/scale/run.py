"""Run synthetic MTConnect agents on distinct loopback ports and measure the Java runtime."""

import argparse
import asyncio
import os
import subprocess
import time
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


def probe(items, assets):
    declarations = "".join(
        f'<DataItem id="x{i}" category="SAMPLE" type="POSITION" units="MILLIMETER"/>'
        for i in range(items)
    )
    return (
        '<MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.0">'
        f'<Header instanceId="1" assetBufferSize="{100 if assets else 0}"/>'
        '<Devices><Device id="d" uuid="machine" name="Machine"><DataItems>'
        f"{declarations}</DataItems></Device></Devices></MTConnectDevices>"
    ).encode()


def streams(items, rate, query):
    last = time.time_ns() * rate // 1_000_000_000
    if query:
        params = parse_qs(query)
        start = int(params["from"][0])
        end = min(start + int(params["count"][0]), last + 1)
    else:
        start, end = last - items + 1, last + 1

    values = "".join(
        f'<Position dataItemId="x{seq % items}" sequence="{seq}" '
        f'timestamp="2026-01-01T00:00:00Z">{seq}</Position>'
        for seq in range(start, end)
    )
    return (
        '<MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.0">'
        f'<Header instanceId="1" bufferSize="1000000" firstSequence="{last - 999999}" '
        f'lastSequence="{last}" nextSequence="{end}"/>'
        '<Streams><DeviceStream uuid="machine"><ComponentStream componentId="d">'
        f"<Samples>{values}</Samples></ComponentStream></DeviceStream></Streams></MTConnectStreams>"
    ).encode()


async def run(args):
    model = probe(args.items, args.assets)
    inventories = Counter()
    delayed = set()
    snapshots = Counter()
    first_sample = None
    last_sample = None

    async def handle(reader, writer):
        nonlocal first_sample, last_sample
        port = writer.get_extra_info("sockname")[1]
        try:
            while True:
                request = await reader.readuntil(b"\r\n\r\n")
                url = urlsplit(request.split(b" ", 2)[1].decode())
                if url.path == "/probe":
                    body = model
                elif url.path == "/assets" and args.assets:
                    inventories[port] += 1
                    body = b'<MTConnectAssets><Header instanceId="1"/><Assets/></MTConnectAssets>'
                elif url.path in ("/current", "/sample"):
                    if url.path == "/current":
                        snapshots[port] += 1
                    else:
                        last_sample = (time.monotonic(), time.process_time())
                        if first_sample is None:
                            first_sample = last_sample
                    body = streams(args.items, args.rate, url.query)
                else:
                    raise ValueError(url.path)
                writer.write(
                    f"HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\n"
                    f"Content-Length: {len(body)}\r\n\r\n".encode()
                )
                # Force a body read to wait even though the HTTP future for headers is ready.
                if url.path == "/sample" and port in delayed:
                    await writer.drain()
                    await asyncio.sleep(args.delay_ms / 1000)
                writer.write(body)
                await writer.drain()
        except (asyncio.IncompleteReadError, ConnectionError):
            pass
        finally:
            writer.close()

    servers = [
        await asyncio.start_server(handle, "127.0.0.1", 0) for _ in range(args.agents)
    ]
    ports = [s.sockets[0].getsockname()[1] for s in servers]
    delayed.update(ports[: args.slow])
    process = await asyncio.create_subprocess_exec(
        "java",
        f"-Xmx{args.heap}",
        "-XX:+ExitOnOutOfMemoryError",
        "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn",
        "-cp",
        f"interop/target/scale{os.pathsep}{args.classpath}",
        "IgnitionScale" if args.host == "ignition" else "Scale",
        str(args.items),
        str(args.rate),
        str(args.interval),
        str(args.seconds),
        ",".join(map(str, ports)),
        args.host,
        str(args.slow),
    )
    try:
        status = await process.wait()
        if status:
            raise SystemExit(status)
        if first_sample and last_sample != first_sample:
            cpu = (last_sample[1] - first_sample[1]) / (
                last_sample[0] - first_sample[0]
            )
            print(f"generator_cpu_cores={cpu:.2f}")
        if args.assets:
            expected = 2 if args.seconds >= 45 else 1
            if len(inventories) != args.agents or min(inventories.values()) < expected:
                raise SystemExit(
                    f"Expected at least {expected} inventory requests per agent"
                )
            print(
                f"inventory_requests={sum(inventories.values())} min_per_agent={min(inventories.values())}"
            )
        if snapshots != Counter(ports):
            raise SystemExit(
                f"Expected one current per agent, saw {snapshots.total()} total"
            )
    finally:
        if process.returncode is None:
            process.kill()
            await process.wait()
        for server in servers:
            server.close()


def positive(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("expected a positive number")
    return number


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("agents", type=positive)
    parser.add_argument("items", type=positive, help="scalar positions per agent")
    parser.add_argument("rate", type=positive, help="observations per second per agent")
    parser.add_argument(
        "--interval", type=positive, default=1000, help="poll delay in ms"
    )
    parser.add_argument("--seconds", type=positive, default=10)
    parser.add_argument("--heap", default="4g")
    parser.add_argument(
        "--assets", action="store_true", help="enable empty asset inventories"
    )
    parser.add_argument("--lib", default="mtconnect-server/target/lib")
    parser.add_argument(
        "--host", choices=["standalone", "ignition"], default="standalone"
    )
    parser.add_argument(
        "--slow", type=int, default=0, help="agents with delayed sample bodies"
    )
    parser.add_argument("--delay-ms", type=positive, default=500)
    args = parser.parse_args()
    if not 0 <= args.slow < args.agents:
        parser.error("leave at least one healthy agent")
    if args.seconds * 1000 <= args.interval:
        parser.error("the measurement window must exceed the poll delay")
    Path("interop/target/scale").mkdir(parents=True, exist_ok=True)
    sources = sorted(Path("interop/scale").glob("*.java"))
    args.classpath = f"{args.lib}/*"
    if args.host == "ignition":
        # Use exactly the SDK and Kotlin libraries resolved by the Gateway build.
        reports = Path("mtconnect-ignition/gateway/target/surefire-reports")
        report = next(reports.glob("TEST-*.xml"), None)
        if report is None:
            parser.error("run mvn verify including mtconnect-ignition/gateway first")
        prop = ET.parse(report).find("./properties/property[@name='java.class.path']")
        # Keep the standalone logger so every mode uses the same log settings.
        for jar in prop.get("value").split(os.pathsep):
            if jar.endswith(".jar") and not Path(jar).name.startswith(
                "logback-classic-"
            ):
                args.classpath += os.pathsep + jar
        sources.append(Path("interop/scale/ignition/IgnitionScale.java"))
    subprocess.run(
        [
            "javac",
            "-cp",
            args.classpath,
            "-d",
            "interop/target/scale",
            *map(str, sources),
        ],
        check=True,
    )
    asyncio.run(run(args))
