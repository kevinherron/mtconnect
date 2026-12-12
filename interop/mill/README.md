# Controlled mill

Use this loopback MTConnect 2.0 fixture to step through conditions, counter
resets and time series. The HTTP source needs only Python 3.11 or later and
a free port 15003. Run all commands from the checkout root.

## Start the mill

Start the [HTTP source](agent.py) in one terminal. The [Java client example](../../docs/client.md)
can read it directly.

```sh
python3 interop/mill/agent.py serve
```

The source stays at `ready` until you [advance it](#step-through-the-fixture-manually).
It serves a fixed cutting tool and unfiltered XML responses. It does not
implement multipart streaming.

## Start the OPC UA server

For OPC UA checks, use [mise](../../README.md#build-and-test) and
[uv](https://docs.astral.sh/uv/). For the full read check, first
[build the server and start the three lab agents](../README.md#test-three-live-agents).
For the mill alone, build with
`mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify`.

In another terminal, copy the [configuration](server.conf) to a new data
directory. Leave `MTCONNECT_BIND_ADDRESS` unset to keep the anonymous
endpoint on loopback.

```sh
mkdir -p interop/target/mill
cp interop/mill/server.conf interop/target/mill/
```

If you are running the mill alone, remove the `cpp`, `dotnet` and `legacy`
lines from **the copy** to avoid polling unrelated services. Then start
the server on port 14840.

```sh
mise exec -- java -jar mtconnect-server/target/mtconnect-server.jar interop/target/mill
```

Browse **Objects → MTConnectDevices → fixture → Mill** at
`opc.tcp://127.0.0.1:14840/mtconnect`. Compare the [probe](http://127.0.0.1:15003/probe)
and [current snapshot](http://127.0.0.1:15003/current) with the OPC UA nodes.
The fixture uses [mill.xml](mill.xml) and [tool.xml](tool.xml) for the device
and cutting tool. The agent ID is `fixture`, the device name is `Mill` and its
UUID is `mill-01`. Under **fixture → Assets**, expand **CuttingTool[EM-12] →
LifeCycle → ToolLife[MINUTES]** to read 86 minutes remaining.

## Compare reads and notifications

Check that the [current state](http://127.0.0.1:15003/state) is `ready`.
Run the commands in order from a third terminal. The first checks Mazak
asset links on the C++ agent. Wait for cutting tools to load or skip that
command if running the mill alone.

```sh
uv run interop/mill/read_mill.py
uv run interop/mill/record.py
```

The scripts write `mill.json` and `events.json` under `interop/target/`.
Use `--output PATH` to save a separate run. The read check skips
[`ValuePrecision`](../../docs/coverage.md#known-limits-and-interpretation)
because the conversion from significant digits is unresolved.
The recorder subscribes to events, PartCount and AverageTemperatureTimeSeries,
advances the fixture, compares notifications with HTTP responses and restores
the initial state. The [read-only verifier](../comprehensive/VERIFIER.md#read-only-comparison-for-either-host)
also works against the stationary mill alone.

## Step through the fixture manually

For manual checks, run `python3 interop/mill/agent.py warning`, then replace
`warning` with each following step. Each state persists until the next command.

| Command | XML sequence | Expected result |
| --- | --- | --- |
| `ready` | 1–11 | Start a new instance at any time. Count 148, temperature 42.75 °C, no active conditions. |
| `warning` | 12 | T01 warning on SystemCondition, severity 500. |
| `fault` | 13–14 | F02 fault, severity 1000. T01 remains active. A message requests inspection. |
| `clear` | 15 | One codeless Normal clears both conditions with distinct, stable ConditionIds. |
| `reset` | 16 | PartCount returns to zero with SHIFT reason 7 and the SemanticsChanged bit. |
| `series` | 17 | One 100 Hz observation yields three points 10 ms apart, ending at 43.5 °C. |

After a manual run or interrupted capture, use `python3 interop/mill/agent.py ready`.
The changing instance identifier lets the server resynchronize after sequence numbers restart.

Stop the HTTP source and server with Ctrl+C. If you started the other
agents, run `docker compose -f interop/compose.yaml down`.
