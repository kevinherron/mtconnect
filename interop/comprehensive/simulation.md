# The native simulation

Six instances of the official [MTConnect C++ agent](https://github.com/mtconnect/cppagent/tree/27e08d59b54558e713b13dbfb3212a6259531fc1)
receive SHDR over a private Compose network. The same image reports 2.8.0.7 for
every station. The schema version selects the document vocabulary and some
agent behavior. This tests current-agent compatibility with older documents.
It cannot establish how historical agent binaries behaved.

## Start the six stations

Use an isolated Compose project and free host ports. You need the
[build tools](../../README.md#build-and-test), Python 3.11 or later, Docker
Compose v2 and [uv](https://docs.astral.sh/uv/). Start at the repository root.

```sh
mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify
cd interop/comprehensive
export COMPOSE_PROJECT_NAME=mtverify-interop
python3 -m unittest test_simulation
python3 simulation.py generate
docker compose config
```

Check the project name, mounts and port bindings before starting the
containers. The six agent ports and control socket bind to IPv4 loopback.
[compose.yaml](compose.yaml) pins the images by digest. To change ports, export
`MTC_REFERENCE_PORT`, `MTC_MODERN_PORT`, `MTC_BEHAVIOR_PORT`, `MTC_V13_PORT`,
`MTC_V18_PORT`, `MTC_V28_PORT` or `MTC_CONTROL_PORT` (default 26509) as needed.
`MTC_ADAPTER_PORT` sets the first of six consecutive internal SHDR ports
(default 7878). Avoid the internal control port 8000. Use the same environment
for generation, Compose and all test commands. If you set overrides after
generation, rerun `python3 simulation.py generate` and `docker compose config`
before starting the services. Generated configuration under
`target/` is mounted read-only. The Gateway tests set `MTC_STATION_DIR` to
a unique absolute directory under their own `target/` for generation, Compose
and the audit, so they can coexist with a running lab. After changing
declarations or adapter code, regenerate and recreate this project's services.

```sh
docker compose up -d --wait
curl -fsS http://127.0.0.1:26502/current
```

The examples use the default ports. When finished, run `docker compose down`
from this directory with the same environment.

| Station | Port | Schema | Reason for inclusion |
| --- | ---: | --- | --- |
| reference | 26500 | 1.4 | Companion baseline. CNC, resources, inspection sensor, tooling, axes and Part 5 interfaces. |
| modern | 26501 | 2.7 | Wire EDM, power and fluid controls, datasets, tables, three-space, assets and vendor namespaces. Latest locally collected XSD. |
| behavior | 26502 | 2.7 | Small controller with a 512-observation ring and replaceable device model. |
| v13 | 26503 | 1.3 | Earlier asset removal and time-series behavior, before 1.4 discrete blocks and reset metadata. |
| v18 | 26504 | 1.8 | Later 1.x with a generated Agent device and a model change timestamp. |
| v28 | 26505 | 2.8 | New ELEVATION sample in METER relative to MEAN_SEA_LEVEL, identified in the 2.8 normative XMI. |

[Machine declarations](machines.py) pair native types, subtypes, units and
initial readings by equipment. A schema enumeration alone cannot establish
what a subtype measures. For example, a drive position and a feeder length
each need a purpose and a unit. The tests check ID uniqueness, reference
targets, duplicate declarations, model replacement and every published
controlled value across reference and modern. Separate `COMPOSITION_STATE`
instances restrict labels to the relevant subtype. Both linear axes have
an ACTUAL position. The motor thermometer sends 95 °F, which the agent
converts to 35 °C. Each statistic uses the SHDR duration suffix `@1.5`.

Some native 1.4 Part 2 terms, including SOUND_LEVEL, DATA_RANGE,
CHUCK_INTERLOCK and LENGTH/USEABLE, lack matching tokens in the collected
1.4 XSD. Modern exercises them with a compatible schema. CLOCK_TIME uses
a modern timestamp event. A native 1.4 timestamp cannot be treated as an
ordinary numeric sample. Manufacturer-specific temperatures share the local
name Temperature with the standard sample, and an optics event shares
Execution. The namespace URI distinguishes all three temperature types
and both event types. Vendor-defined energy and volume measurements use
JOULE and LITER. The manufacturer supplies those measurement semantics.

## Drive the machine

The adapter supplies the initial snapshot on every connection and holds it
until directed. A control acknowledgement gives the UTC timestamp written to
SHDR. The agent may still be processing it. The automated checks wait for
native observations, then for the corresponding UA sequence or asset hash.

```sh
python3 simulation.py step behavior warning
python3 simulation.py step behavior fault
curl -fsS http://127.0.0.1:26502/current
python3 simulation.py step behavior clear
python3 simulation.py step behavior normal
python3 simulation.py send behavior 'voltage|-4.25'
python3 simulation.py step behavior reset
python3 simulation.py cycle behavior --interval 2
```

Stop the continuous cycle with Ctrl+C before any audit. Use `step AGENT ACTION`
for individual operations.

| Station | Actions | Observation |
| --- | --- | --- |
| reference, modern | `enum0`, `enum1`, … | Advance each label list in parallel. Eight steps on reference and two on modern. |
| behavior | `warning`, `fault`, `escalate`, `clear`, `normal`, `unavailable` | Two concurrent codes, escalation, individual and uncoded clears, disconnected condition. |
| behavior | `bounds`, `offline`, `counter`, `message`, `repeat`, `rate` | −48, 0 and 48 V, unavailable readings, SHIFT reset, coded message, duplicate blocks and series, 50 Hz series. |
| modern | `patch` | Change one key and delete another in both the dataset and table. |
| modern, behavior | `asset`, `modify`, `remove`, `retool`, `material` | Add EM-12, change its life, remove it, replace it with EM-13, or add raw stock RM-1. |
| behavior | `replace`, `restore` | Replace the spindle with a gauge, change counter class and significant digits, then restore the model. |
| behavior | `overrun` | Send 2,000 counter updates to evict an earlier cursor. |
| all | `disconnect`, `reconnect`, `reset` | Close or reopen SHDR, or send that station's baseline observations. |

`reset` replays readings. Use `restore` before `reset` after a model change.
Asset history and sequence numbers persist until the C++ process restarts.
For a clean run use `docker compose up -d --force-recreate --wait` on this
private project.

## Collect evidence

Choose one of these commands. The native audit exercises the HTTP endpoints.
The full suite includes that audit and launches its own OPC UA server. Use
a fresh output directory and run one suite at a time.

```sh
# HTTP only
mise exec -- python3 native.py --exercise --output target/native-capture --no-xsd

# HTTP and OPC UA
mise exec -- uv run suite.py --project "$COMPOSE_PROJECT_NAME" --output target/full-capture --no-xsd
```

Both commands send data to the simulated machines. In the full suite, the
enum sweep changes reference and modern. The live transition test changes modern
and behavior and **stops and starts the behavior container**. Before doing
so it checks the Compose project, service, checkout, config path and loopback
bindings and addresses that container by ID. It may restart behavior at the
beginning of a repeated run to clear prior asset history.

`native.py` stores the generated input, raw XML documents, two parts of a real
multipart stream and a JSON report with agent versions, instance IDs, hashes,
check details and fixture paths. It checks XPath, device and sequence filters,
point order, rate, duration, typed errors and inventory. [NativeClient.java](NativeClient.java)
repeats the main HTTP operations through the Java 17 client using only
`mtconnect-client/target/classes`. Omit `--exercise` from the HTTP-only
command to avoid sending a coded message.

### Include schema validation

The examples skip XSD checks. To enable them, install `xmllint` with schema
support (tested with libxml2 2.15.2), set `MTC_XSD_DIR` to your local
[schema collection](https://schemas.mtconnect.org/) and omit `--no-xsd`.
For `native.py` alone you can also pass `--schemas PATH`. The default is
`~/Documents/MTConnect OPC UA/Native MTConnect/XML schemas`.

Provide `Common/xlink.xsd` and directories for 1.3, 1.4, 1.8 and 2.7 with
the Devices, Streams, Assets and Error schemas used by each station, for
example `2.7/MTConnectStreams_2.7_1.0.xsd`. Validation runs offline in a
temporary directory. Separate XSD substitution-group declarations cover the
two vendor namespaces without modifying the native XSD.

The original collection lacked 2.8 schemas, so the audit always skips 2.8
validation. Missing expected files or unexpected diagnostics fail the audit.
`native.py --strict` also fails on known differences.

### What to inspect in native.json

| Document | Observed difference |
| --- | --- |
| Generated Devices vs live 1.4 probe | Generated child order validates. The agent moves References before Components and CalibrationDate before FirmwareVersion. |
| 1.4 current | Native Part 3 uses ACTIVE/INACTIVE for AxisInterlock and includes Mass. The compatibility XSD requires YES/NO and lacks the Mass element. |
| Initial filtered sample | The agent's initial UNAVAILABLE AmperageTimeSeries omits sampleCount on all XSD-tested versions. The 1.8 and 2.7 numeric lists also reject UNAVAILABLE. A populated series has three points at 100 Hz. An evicted startup record is reported as skipped. |
| 1.8 error | The native error header includes deviceModelChangeTime, rejected by this XSD. |
| 2.7 error | The typed OutOfRange element retains a legacy errorCode attribute. The XSD rejects it. The Java client should still deliver an AgentException with OUT_OF_RANGE. |
| 2.7 message | A distinct coded SHDR message produces nativeCode. The collected MessageType extends StringEventType without this attribute. The ordinary uncoded message validates. |
| 2.7 assets | The agent includes hash on active CuttingTool and RawMaterial elements. The collected XSD rejects it. |

The 1.8 Devices XSD requires an Agent declaration. The loader logs
`Failed to parse device, skipping` for that placeholder and synthesizes
its own Agent. The audit requires the actual Trial18 device and all its
data items. A 1.4 Device with a version attribute caused this loader to
reject the device, so the baseline omits that optional field. End-of-stream
messages in agent logs can also come from deliberately closing a multipart
stream after two parts.

### Why these agent inputs work

The [agent lifecycle](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/agent_lifecycle.cpp#L433-L499)
synthesizes AssetChanged from 1.2, AssetRemoved from 1.3, discrete change
events from 1.5, AssetCount from 2.0 and AssetAdded from 2.6. The
[asset implementation](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/agent.cpp#L225-L271)
adds hashes from 2.2. Reusing a removed asset ID can produce AssetChanged,
because the removed record remains in storage. Repeated identical discrete
blocks appear in sample, while the pinned agent suppresses identical time
series even with adapter duplicate filtering disabled.

The [SHDR mapper](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/pipeline/shdr_token_mapper.cpp)
handles conditions, assets and composite observations. A multiline
[deviceModel command](https://github.com/mtconnect/cppagent/blob/27e08d59b54558e713b13dbfb3212a6259531fc1/src/mtconnect/agent.cpp#L952-L955)
is enabled only on behavior. The [upstream test suite](https://github.com/mtconnect/cppagent/tree/27e08d59b54558e713b13dbfb3212a6259531fc1/test_package)
includes asset, configuration, table and data-set examples. Impossible
states, ambiguous sources and malformed responses belong to the separate
controlled HTTP tests. Their evidence has a different origin.
