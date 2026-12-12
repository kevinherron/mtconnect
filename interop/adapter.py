"""A repeating SHDR input cycle for the robot and washer agents."""

import asyncio
from datetime import UTC, datetime


def robot(tick):
    moving = tick < 20
    yield "avail|AVAILABLE|program|pick.nc"
    yield f"angle|{tick * 15}|load|{70 if moving else 5}"
    yield f"execution|{'ACTIVE' if moving else 'READY'}"
    yield "system|NORMAL||||"


def washer(tick):
    yield f"avail|AVAILABLE|temp|{35 + tick}|speed|{1200 + 5 * tick}"
    if tick < 12:
        yield "system|NORMAL||||"
    elif tick < 18:
        yield "system|WARNING|P01|1|HIGH|Temperature rising"
    else:
        yield "system|FAULT|P01|2|HIGH|Overtemperature"


async def serve(reader, writer):
    source = robot if writer.get_extra_info("sockname")[1] == 7878 else washer
    print(f"{source.__name__} connected")
    tick = 0

    try:
        while True:
            timestamp = datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
            for line in source(tick):
                writer.write(f"{timestamp}|{line}\n".encode())
            await writer.drain()
            tick = (tick + 1) % 24

            try:
                async with asyncio.timeout(1):
                    while line := await reader.readline():
                        if line.startswith(b"* PING"):
                            writer.write(b"* PONG 1000\n")
                            await writer.drain()
                    return
            except TimeoutError:
                pass
    except ConnectionError:
        pass
    finally:
        writer.close()
        print(f"{source.__name__} disconnected")


async def main():
    servers = [
        await asyncio.start_server(serve, "0.0.0.0", port) for port in (7878, 7879)
    ]
    await asyncio.gather(*(server.serve_forever() for server in servers))


if __name__ == "__main__":
    asyncio.run(main())
