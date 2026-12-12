# Interoperability tests

Run the commands below from the checkout root. Start with the
[build tools](../README.md#build-and-test). The Python OPC UA checks use
[uv](https://docs.astral.sh/uv/) and Python 3.11 or later. The first run
can download Python packages.

| Goal | Check | What it changes |
| --- | --- | --- |
| Check the Java parser without a live agent | [Replay saved XML](#replay-saved-xml) | Reads four local files |
| Measure agent count, model size and update rate | [Scalability tests](scale/README.md) | Starts temporary loopback agents and a Milo server |
| Exercise the installed Ignition module | [Gateway tests](../docs/gateway-tests.md) | Creates disposable Gateways and private fixtures, including optional live and six-station runs |
| Exercise HTTP and multipart streams | [Three live agents](#test-three-live-agents) | Starts a local Compose lab |
| Step through conditions and time series | [Controlled mill](mill/README.md) | Advances a local Python fixture |
| Compare a stationary agent with an existing standalone or Ignition server | [Read-only verifier](comprehensive/VERIFIER.md#read-only-comparison-for-either-host) | Saves native XML and OPC UA results locally |
| Test the mapping and recovery without Docker | [Loopback suite](comprehensive/README.md#run-without-docker) | Runs temporary HTTP sources and a standalone server |
| Exercise the companion model and recovery across six agents | [Full simulation](comprehensive/README.md#run-the-simulation) | Changes assets and models and restarts a container in an isolated project |

All lab endpoints are for local testing. Keep captures under an ignored
`target/` directory and review their contents before sharing them.

## Replay saved XML

```sh
mise exec -- mvn -pl mtconnect-client -am verify
mise exec -- java -cp mtconnect-client/target/classes interop/VerifyAgents.java --offline
```

The [fixtures](fixtures/) are response bodies from the synthetic devices below.
The legacy probe and current documents use different vendor namespaces for the
pump and its readings. The robot response contains a large unsigned instance ID
and fractional timestamps. The .NET error response includes an empty optional
timestamp. New captures will have different clocks, identifiers and sequences.

The [client test resources](../mtconnect-client/src/test/resources/) are a
separate set of MTConnect 2.0 responses from the public demo agent. They
include machine identifiers, operating system and user information, and
66 cutting tools. The captures have different timestamps and inventory
counts. The Maven tests read them offline. See [NOTICE](../NOTICE) for provenance.

## Test three live agents

Use Docker with Compose and leave TCP ports 15000–15002 free. The legacy
image builds the C++ agent from a pinned upstream archive. The first build
needs network access. These commands use the `mtconnect` Compose project by
default. Use a separate project name if that name is already in use.

```sh
mise exec -- mvn -pl mtconnect-server -am verify
docker compose -f interop/compose.yaml up --build -d --wait --wait-timeout 60
mise exec -- java -cp mtconnect-client/target/classes interop/VerifyAgents.java
```

[VerifyAgents](VerifyAgents.java) replays the fixtures, then checks device and
item identity, asset lookup, sequence continuity, errors and multipart streams.
The [Compose file](compose.yaml) binds the agents to host loopback.

| Service | Example request | XML | What to look for |
| --- | --- | --- | --- |
| `cpp` | [Mazak probe](http://127.0.0.1:15000/Mazak/probe) | 2.3 | The [C++ demo](https://hub.docker.com/r/mtconnect/demo) replays OKUMA and Mazak recordings and cutting tools. Its header reports the software version 2.8.0.7. |
| `dotnet` | [Robot current](http://127.0.0.1:15001/Robot/current) | 2.7 | [MTConnect.NET](https://github.com/TrakHound/MTConnect.NET) publishes a changing angle, discrete execution state and a condition. |
| `legacy` | [Wash current](http://127.0.0.1:15002/Wash/current) | 1.3 | A [source build](legacy/Dockerfile) of C++ 1.3.0.17 serves vendor pump data and recurring faults. Keep it isolated. |

The C++ service replays recordings from the upstream image. The [adapter](adapter.py)
feeds the robot and washer. They reuse some IDs to test isolation between
agents. The washer cycles through Normal, Warning and Fault every 24 seconds.

If a service fails its health check, inspect `docker compose -f interop/compose.yaml logs`.
If you only need the Java checks, stop the lab with
`docker compose -f interop/compose.yaml down`. Otherwise leave it running.

## Check OPC UA values and events

Stop any other local server on port 4840. With the agents running, use a
separate data directory. Leave `MTCONNECT_BIND_ADDRESS` unset to keep the
anonymous development endpoint on loopback.

```sh
mkdir -p interop/target/lab
cp interop/server.conf interop/target/lab/
mise exec -- java -jar mtconnect-server/target/mtconnect-server.jar interop/target/lab
```

In another terminal, run the independent [asyncua checks](verify_ua.py).
Allow up to a minute for a full washer condition cycle.

```sh
uv run interop/verify_ua.py
uv run interop/audit_mapping.py --endpoint opc.tcp://127.0.0.1:4840/mtconnect
```

The first command checks diagnostics, metadata, units, asset XML, subscriptions
and condition events against the agents. The [audit](audit_mapping.py) compares
each data item's type, references, metadata, status, value and source time.
It writes `interop/target/inventory.json` and exits nonzero on a mismatch.
Inspect `skip` entries for comparisons it could not make, such as a missing
units declaration or a reading with no matching native timestamp.

To test recovery, run `uv run interop/verify_ua.py --restart` only when you
have exclusive use of this lab. It stops and restarts the legacy agent.
The washer should report lost communication while the robot keeps updating.
The same subscription should then receive good washer values again.

Stop the server with Ctrl+C. When finished, run
`docker compose -f interop/compose.yaml down`.

The optional [desktop helpers](desktop/README.md) use
[ui-sandbox](https://github.com/digitalpetri/ui-sandbox) and the private Nova
client. All checks above work without either tool.
