# Verify the OPC UA mapping

For an existing standalone server or Ignition Gateway, use the
[read-only verifier](VERIFIER.md). The full suite below runs against its own
six-agent simulation. **It modifies assets and device models, fills the agent
buffer and restarts a container.** Use an isolated Compose project.

To exercise the same six stations through a disposable Ignition Gateway, run
the [Gateway tests](../../docs/gateway-tests.md) with `-Dgateway.groups=simulation`.
`SimulationIT` provisions and removes its own Compose project. It runs the
controlled two-source workload, native audit, mapping comparison, enum sweep,
subscriptions and C++ transitions. Testcontainers forwards just the two
controlled HTTP listeners to the Gateway.
It skips XSD checks by default. To include
[schema validation](simulation.md#include-schema-validation), add
`-Dgateway.schemas="/absolute/path/to/XML schemas"`.

The Gateway coverage check requires all five UA captures to pass and enforces
the shared baseline except for standalone JVM diagnostics and server-wide
ConditionRefresh. It requires live condition identity. That rule also checks
retained events during refresh, so its Gateway coverage is partial.

The [catalog](CATALOG.md) identifies the published definitions and requirements.
The [mapping decisions](DECISIONS.md) explain how the binding handles conflicting
definitions. See the [station guide](simulation.md) for agent versions, port
overrides, controls and known schema differences.

## Run without Docker

Use Python 3.11 or later, [uv](https://docs.astral.sh/uv/) and the
[repository's build tools](../../README.md#build-and-test). Start at the
checkout root. The scripts launch `java` and `jcmd` as subprocesses. Use
`mise exec --` as shown if the pinned JDK is not already on `PATH`.

```sh
mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify
cd interop/comprehensive
uv run --with asyncua==2.2.0 python -m unittest discover -v
python3 catalog.py --output target/catalog.json
mise exec -- uv run behavior.py --cycles 2 --output target/fast
```

The unit tests check the verifier against deliberately incorrect inputs.
[behavior.py](behavior.py) starts two loopback HTTP sources and a temporary
standalone server. It checks the controlled mill, subscriptions and recovery.
Its inventory includes the [mill tool](../mill/tool.xml) and Mazak face mill
`M8015P520ZN1.77` from the [recorded inventory](../../mtconnect-client/src/test/resources/MTConnectAssets_2.0.xml).
The snapshot compares tool and item life, status arrays, location, measurements,
nominal values, engineering units and source times against the captured XML.
Set `--cycles 0` to skip the recovery workload.

## Run the simulation

Build the server as above and continue in `interop/comprehensive`. Use Docker
Compose, a fresh project name, free [station ports](simulation.md#start-the-six-stations)
and an unused output directory. Generation overwrites the station files under
`target/`. Use a separate station directory per project. Keep port overrides and the
project name in the same shell for generation, Compose and the suite.

```sh
export COMPOSE_PROJECT_NAME=mtverify-review
python3 simulation.py generate
docker compose config
```

Inspect the resolved project, read-only mounts and loopback bindings before
starting it. The following run needs no local schema downloads. It reports
each skipped XSD check. To include [schema validation](simulation.md#include-schema-validation),
install `xmllint`, set `MTC_XSD_DIR` and omit `--no-xsd`.

```sh
docker compose up -d --wait
mise exec -- uv run suite.py --project "$COMPOSE_PROJECT_NAME" --output target/review --no-xsd
python3 coverage_report.py target/review --output target/coverage.json
```

[The suite](suite.py) checks container identity and ports, runs the loopback
checks and starts a separate temporary standalone host for the simulation.
It compares [native responses](native.py) with [Java client reads](NativeClient.java)
and checks the [OPC UA graph](verify.py) against expectations derived from XML.
It then exercises [enum labels](enum_sweep.py), [subscriptions](subscriptions.py)
and [agent transitions](cpp_transitions.py). For a longer recovery run,
add `--cycles 120` and use a fresh deployment and output directory.

During the C++ transitions, the client browses from Assets through
`CuttingTool[EM-12] → LifeCycle → ToolLife[MINUTES]`. It keeps one monitored
item through addition (86 minutes), modification (72), removal
(`BadNodeIdUnknown`) and re-addition (86). Inspect the four
`Retained ToolLife notification` rows in `cpp-checks.json` for the same
subscription and monitored item, the Double values, source timestamps and
quality. Each row links to the corresponding native asset response. The
voltage subscription must report communication loss and recovery across a
buffer overrun and again across a container restart. During the outage,
`cpp-peer-current.xml` supplies a fresh voltage and timestamp for the same
item ID on the healthy modern station.

Stop the project with `docker compose down` in the same shell, including
after failures. Save container logs with `docker compose logs > target/compose.log`
before teardown if you need to investigate a failure.

## Inspect results

The suite exits nonzero on unexpected results or lost coverage. See
[regression checks](CATALOG.md#detect-regressions) before changing the
[coverage thresholds](coverage-floor.json). Inspect `native.json` for protocol
diagnostics and the `*checks.json` files for expected and actual values.

A `known` native result matches a [documented agent or schema difference](simulation.md#what-to-inspect-in-nativejson).
A `skip` means the check did not run. Neither counts as positive evidence.
For a Gateway run, look under
`mtconnect-ignition/gateway-tests/target/mtc-ignition-*/capture/` for
`coverage.json`, native XML and the comparisons. The following manifest
and report apply only to the standalone suite.

The standalone suite writes `run.json` before the final coverage check.
Confirm the exit status even if the manifest exists.

Keep the capture directory and the scripts used for the run unchanged.
The report checks their hashes and combines the comparisons, XML and
coverage summary into one file. Write it **outside** the capture directory.

```sh
python3 report.py target/review --out target/report.json
```

## Browse the simulation

With the isolated agents running and no suite in progress, start a temporary
server with `mise exec -- python3 lab.py --port 26484`. Connect an OPC UA client to
`opc.tcp://127.0.0.1:26484/mtconnect` with anonymous access and policy `None`.
Use the [simulation commands](simulation.md#drive-the-machine) from another
terminal to change the readings. Stop the server with Ctrl+C before teardown.
