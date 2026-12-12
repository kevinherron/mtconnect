# Ignition Gateway integration tests

Use these tests before releasing the [Ignition driver](ignition.md) or changing
Ignition, Milo or the module dependencies. They install the Maven-built
`MTConnect-Driver-unsigned.modl` in real Ignition 8.3.11 containers. The normal
[build](../README.md#build-and-test) requires no Docker daemon.

## Run the routine suite

Run from the checkout root. Review [the pinned tool versions](../.mise.toml)
and run `mise trust` and `mise install` once. Use a local Docker engine with
Linux containers and permission to run Testcontainers, including its resource
reaper. Allow Maven to reach the Ignition SDK repository and Docker to pull
Ignition and the Python fixture. The tests accept the Ignition image license
for their temporary Gateways. Use a runner where you are authorized to do so.

```sh
mise exec -- mvn -B -ntp -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am clean verify
```

The [profile](../mtconnect-ignition/pom.xml) adds a [test-only Maven module](../mtconnect-ignition/gateway-tests/pom.xml).
`-am` builds the driver and runs its archive checks before Failsafe starts.
The client classpath excludes the driver, its generated model and the
Ignition SDK. Testcontainers, JUnit and the external client stay outside
the deployed module.

For a shorter edit cycle, select classes or methods with `gateway.test`.
The standard `it.test` option also affects upstream packaging tests.
Quote expressions containing shell metacharacters.

```sh
mise exec -- mvn -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am verify \
  -Dgateway.test=PermissionsIT,TagsIT
mise exec -- mvn -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am verify \
  '-Dgateway.test=RecoveryIT#resynchronizes*'
mise exec -- mvn -Pgateway-tests spotless:apply
```

## What the tests exercise

The [JUnit fixtures and tests](../mtconnect-ignition/gateway-tests/src/test/java/com/kevinherron/ignition/mtconnect)
share one Gateway and one controlled agent container per routine Failsafe JVM.
Each test creates its own OPC UA session and Gateway device resources.
Tests run serially, remove those resources and close subscriptions. A test
that changes Gateway defaults restores them even on failure.

| Class | Observable checks |
| --- | --- |
| `CommissioningIT` | Active module, driver registration, add/edit form, defaults, rejected creation and edits, TLS hostname checks, embedded header rotation, failed and repaired file-backed secret reference |
| `AddressSpaceIT` | Two agents with identical machine IDs, both browse trees, escaped names, namespace URIs, references, type definitions, metadata, units, ranges, read-only values and dynamically decoded structures |
| `SubscriptionIT` | Independent sessions, initial values, timestamp filters, quality, monotonic sequence progress, time-series bursts, counter reset, modifying sampling and disabling and resuming a monitored item |
| `EventsIT` | Server, device and component notifications, simultaneous conditions, changes and clears, event IDs, live summaries and quality during loss and recovery |
| `PermissionsIT` | Explicit and inherited grants, active and idle subscriptions, live changes before and after server replacement, authenticated and anonymous reads and event routing |
| `AssetIT` | Tool and insert life, native timestamps, thresholds, partial inventories, obsolete HTTP responses, removal, rediscovery and communication failures |
| `RecoveryIT` | Startup outage, malformed probe, mismatched snapshot, healthy peer, restart, cursor gaps, overrun, malformed, truncated, delayed and compressed oversized responses, model changes moving a live axis between devices |
| `LifecycleIT` | Edit, rename, disable, delete, repeated recreation, polling and inventory worker counts, full Gateway restart with encrypted credentials and a disabled device |
| `TagsIT` | Four real OPC tags in a temporary provider, periodic and zero-interval groups, timestamp-only changes, read access changes, quality propagation and automatic recovery after OPC UA server replacement and Gateway restart |

[Provisioning](../mtconnect-ignition/gateway-tests/src/test/java/com/kevinherron/ignition/mtconnect/Provisioning.java)
uses `testcontainers-ignition`, a private network and random loopback ports.
Only these disposable Gateways accept unsigned modules, allow anonymous OPC UA
and expose tag providers. The fixture creates a new administrator password,
API key and HTTPS identity per lab. The authenticated test uses a generated
client certificate, mutual trust and Basic256Sha256 with SignAndEncrypt.
These commissioning settings are for isolated tests.

On 8.3.11 a denied Value item fails at creation. An existing item can instead
change quality when access is revoked. A client can create an event item on
a restricted component, so the tests check the delivered events in order.
After a grant, the first event must be the newly authorized one. Delivery
to a second, authorized session proves the earlier events were processed.

The [fixture server](../mtconnect-ignition/gateway-tests/src/test/resources/mill_server.py)
extends the [controlled mill](../interop/mill/README.md). A separate path per
machine isolates history, native XML, inventory, request counters and fault
controls. Ignition queries it over the container network. Tests issue commands
and read native XML through a mapped loopback port. They wait for specific UA
reports, cursor positions, resource health or request counts.

Ignition owns the subscriptions behind its OPC tags. `TagsIT` observes those
tags through an anonymous external client. The built-in OPC connection is
authenticated. With anonymous-only device access, the external client must
still read the device while the tags report `Bad_UserAccessDenied`.

`TagsIT` imports the tags once, replaces the OPC UA
server by editing its configuration and checks that the server start time
changed. It then restarts the Gateway and checks both modules' startup times.
After each restart the same tags must report new native values and timestamps
without another import. Ignition may recreate the underlying monitored items.
**External sessions reconnect and create new subscriptions** after server
replacement. These tests do not hot-unload the OPC UA module. Ignition retains
its own server-wide ConditionRefresh handlers.

## Extended runs

The default profile excludes the three tags below. Use `gateway.groups` to
select one or combine JUnit tag expressions. Selecting a tagged class with
`gateway.test` also requires its tag to be included. For example,
`-Dgateway.groups='!soak'` runs routine, live and simulation tests together.

The live and simulation runs also need Docker Compose v2, Python 3.11 or
later and [uv](https://docs.astral.sh/uv/). They run the repository's
independent asyncua verifiers. Use a Docker host that can mount this checkout.
Each run uses a unique Compose project and new port assignments. It mutates
only that project. Leave existing interop labs running if needed.

### Three live implementations

```sh
mise exec -- mvn -B -ntp -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am verify \
  -Dgateway.groups=live
```

`LiveAgentsIT` starts a Gateway without the archive, uploads and installs it
through the module API, then restarts the Gateway. The container enables and
accepts this driver ID during commissioning. Check for an active module after
restart even when the upload API reports success.

After all three devices connect, the test uploads the candidate again and
restarts. It checks that Ignition logged the upgrade, compares the saved
configurations and runs the wire checks on the replacement. This covers
reinstalling the same version. Test migrations from older releases separately.

The [three-agent lab](../interop/README.md#test-three-live-agents) builds a
legacy C++ agent from a pinned archive, which requires BuildKit and network
access on the first run. The [inventory audit](../interop/audit_mapping.py)
compares all probe declarations and checks available values. The test
rejects skipped comparisons except engineering units absent from the probe.
The [wire checks](../interop/verify_ua.py) match timestamps and values against
native history, check cutting tool XML, follow a complete washer alarm cycle
and restart the legacy container while the .NET robot continues reporting.

### Six C++ stations

```sh
mise exec -- mvn -B -ntp -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am verify \
  -Dgateway.groups=simulation
```

`SimulationIT` generates a private copy of the [six stations](../interop/comprehensive/simulation.md)
and runs the [shared suite](../interop/comprehensive/suite.py) against the
Gateway endpoint. The [controlled workload](../interop/comprehensive/behavior.py)
also starts two loopback HTTP sources. Testcontainers forwards those two ports
to the Gateway using its port-forwarding helper image. The Python verifier
owns the sources and publishes their assigned ports in the run directory.

The controlled workload, native audit, graph comparison, vocabulary sweep,
Publish checks and C++ transitions cover MTConnect 1.3–2.8, vendor extensions,
data set and table patches, condition events, filters, tool changes, model
replacement, buffer loss, restart and peer isolation. All five UA captures
must be present and every UA comparison must pass. The test enforces the
[shared coverage baseline](../interop/comprehensive/coverage-floor.json)
except for standalone JVM diagnostics and server-wide ConditionRefresh.
Live condition identity is required. Its combined rule remains partial
because it also requires refresh replay.

By default the native audit skips XSD validation. To enable it, install
`xmllint` with schema support and pass the absolute path to the
[local schema collection](../interop/comprehensive/simulation.md#include-schema-validation).

```sh
mise exec -- mvn -B -ntp -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am verify \
  -Dgateway.groups=simulation \
  -Dgateway.schemas="$HOME/Documents/MTConnect OPC UA/Native MTConnect/XML schemas"
```

The shared native audit skips 2.8 schema validation. Review `known` and
`skip` results separately. Neither counts as a pass.

### Sustained recovery

```sh
mise exec -- mvn -B -ntp -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am verify \
  -Dgateway.groups=soak -Dgateway.soak.minutes=15
```

`SoakIT` uses the routine fixtures. The duration defaults to 15 minutes and
accepts 1–90. It finishes the current cycle and runs each fault at least once.
It keeps subscriptions active across repeated faults while a healthy machine
changes, sessions join and leave, alarms fire and clear, tool counters move and
a model changes. It requires a fresh sample after each resynchronization.
Checkpoints compare each device's instance and cursor to native `/current`,
verify unique nodes and device health, count workers and check the Gateway
deadlock report. A passing soak establishes repeated recovery over the
configured period. It cannot establish months of uptime or rule out heap leaks.

## Diagnose failures and use in CI

* Start with `mtconnect-ignition/gateway-tests/target/failsafe-reports/`.
  Check the first failing assertion and its expected value, status or timestamp.
  For routine and soak failures, compare the last mill commands and native
  request counts in the test output with `target/gateway.log` in the same module.
  The Gateway can report a failed subscription transfer when its OPC UA server
  is replaced. Check for fresh tag values and timestamps after recovery.
  When selecting individual tests, use `clean verify` for a fresh report
  directory or check timestamps to avoid reading results from an earlier run.
* Extended runs print their `target/mtc-ignition-*/` directory. It contains
  Gateway and Compose logs and a log for each command. Read `inventory.json`
  and `live.log` for moving agents. For the six stations inspect
  `capture/native.json`, `capture/*checks.json`, `capture/coverage.json` and the
  corresponding XML. A file can exist after a partial run. Check Maven's exit
  status and the actual test and comparison counts.
* Normal cleanup removes the containers and networks. If a job was killed,
  inspect the exact generated project with `docker compose ls` and the
  preserved logs before removing its resources. Avoid global Docker cleanup.
  Logs and captures can contain machine identifiers. Keep them private.
* Keep [ordinary CI](../.github/workflows/build.yml) Docker-free. Add a separate
  trusted Linux job for the opt-in commands. Use a fresh checkout per job, allow
  time for cold image builds and archive the above diagnostics on failure before
  cleaning. Run the routine suite on driver changes. Run all groups and inspect
  native skips before a release or dependency upgrade.
* The image version defaults to `ignition-sdk.version`. To check runtime
  compatibility, pass `-Dignition.image.version=8.3.11` with the candidate
  image tag substituted. For a full upgrade, also align the SDK and internal OPC
  UA dependencies in [the driver POM](../mtconnect-ignition/pom.xml) and check
  the Milo version provided by the image in the Gateway log.

The suite does not verify signed distribution trust, Designer interactions,
redundancy, tag history, alarms configured in Ignition or a customer's network
and identity providers. Test the signed release artifact separately.
