# Interoperability tests

Run the commands below from the checkout root. Start with the
[build tools](../README.md#build-and-test).

| Goal | Check | What it changes |
| --- | --- | --- |
| Check the Java parser without a live agent | [Replay saved XML](#replay-saved-xml) | Reads four local files |
| Exercise HTTP and multipart streams | [Three live agents](#test-three-live-agents) | Starts a local Compose lab |
| Step through conditions and time series | [Controlled mill](mill/README.md) | Advances a local Python fixture |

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
mise exec -- mvn -pl mtconnect-client -am verify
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
Stop the lab with `docker compose -f interop/compose.yaml down`.
