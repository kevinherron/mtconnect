# Sizing the MTConnect runtime

On one Linux workstation the shared runtime connected to **1,000 agents
with 1,000 scalar positions each**, polling once a second. The million-item
model used 9.5 GiB of live Java heap. The process peaked at 15.9 GiB of
resident memory. Allow room for startup, garbage collection and model
replacement when sizing a host.

These short loopback measurements give a starting point for sizing. The test
runs the HTTP client, XML decoder, follower, shared runtime and Milo address
space. It excludes Ignition, TLS, network delay, external OPC UA clients and
subscriptions. It uses one flat device per agent, without conditions, time
series or populated asset inventories. Measure representative devices and
subscriptions before sizing a deployment.

See [shared polling](POLLING.md) for 5,000-agent runs, delayed HTTP bodies
and the comparison between standalone and Ignition OPC UA module executors.

## Run a case

From the repository root, use the [build tools](../../README.md#build-and-test)
and Python 3.11 or later. No third-party Python packages are required.

```sh
mise exec -- mvn -B -ntp -pl mtconnect-server -am verify
mise exec -- python3 interop/scale/run.py 10 100 100
```

Arguments are agent count, positions per agent and observations per second
**per agent**, distributed round-robin over the positions. Each agent listens
on a distinct ephemeral loopback port. At 1,000 agents allow at least 2,000
file descriptors for the simulator alone, plus headroom for the runtime's
connections and HTTP buffers. Run large cases on a host with
enough free RAM. The Java child exits on heap exhaustion.

```sh
# Vary agent count, model size, update rate and poll delay independently.
mise exec -- python3 interop/scale/run.py 1000 100 100
mise exec -- python3 interop/scale/run.py 100 2500 100
mise exec -- python3 interop/scale/run.py 100 100 10000
mise exec -- python3 interop/scale/run.py 1000 100 100 --interval 100

# Include periodic inventory requests and legacy probe checks.
mise exec -- python3 interop/scale/run.py 1000 100 100 --assets --seconds 65

# Large heap required.
mise exec -- python3 interop/scale/run.py 1000 1000 100 --heap 16g --seconds 8
```

Use `--lib` to compare a saved copy of another build's
`mtconnect-server/target/lib`. The harness compiles against those same jars.
Use a fresh JVM for each case.

## Agent count and model size

The standalone runs below hold the input rate at 100 observations/s per agent
with a one-second poll delay. Runs used Temurin 17.0.21.1+2, Milo 1.1.8, Linux, a Ryzen 9 7950X
(16 cores, 32 hardware threads) and 60 GiB of RAM. The JVM used a 4 GiB maximum
heap except for the last row, which used 16 GiB. Each run measured eight
seconds on a shared machine. Timing and peak RSS vary between runs.

| Agents | Items/agent | Total items | All connected | Live heap MiB | Peak RSS MiB | Java threads |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | 100 | 1,000 | 0.17 s | 40 | 399 | 43 |
| 100 | 100 | 10,000 | 0.44 s | 130 | 558 | 49 |
| 1,000 | 100 | 100,000 | 1.57 s | 1,047 | 2,350 | 49 |
| 1,000 | 1,000 | 1,000,000 | 11.85 s | 9,735 | 16,282 | 49 |

The following earlier measurements varied the distribution of items with
a dedicated follower thread per agent. They illustrate the memory cost of
the installed model before asynchronous polling.

| Agents | Items/agent | Total items | Live heap MiB |
| ---: | ---: | ---: | ---: |
| 100 | 1,000 | 100,000 | 1,011 |
| 1 | 100,000 | 100,000 | 1,023 |
| 100 | 2,500 | 250,000 | 2,454 |

For this model, budget roughly **10 KiB of live heap per position** in addition
to the server and agent overhead. Each position creates nine Milo variables
including metadata. A heap histogram for the 100,000-position device showed
about 900,000 variables and 2.9 million references. Longer IDs, optional
metadata and [structured assets](../../docs/binding.md#structured-assets)
change the cost. Keeping the rate fixed at 10,000 observations/s across
100 agents, raising the item count from 10,000 to 250,000 raised heap by
2.3 GiB while polling CPU stayed near 0.13 cores.

With the same 4 GiB maximum heap, 100 agents with 4,500 items each exhausted
the Java heap during startup. The isolated child exited with
`Terminating due to java.lang.OutOfMemoryError: Java heap space`. A document
limit alone cannot protect the process from the combined live model.

The [document limits](../../docs/client.md#transport-and-resource-limits)
apply separately to each response. At 350,000 positions on one agent the
probe was 25.6 MiB but the current snapshot was 36.9 MiB. The client reported
`MtConnectParseException: Document byte limit exceeded` and the agent failed
to synchronize. Raising the default 32 MiB limit also increases the memory
a single response can consume. The 500,000-element limit still applies.

## Optimization results

Each run used 1,000 agents, 100 positions each, 100 observations/s per
agent and a one-second delay. The intermediate build shared inventory
workers and still had a dedicated polling thread per agent.

| Measurement | `0ffb3f2` | Shared inventory | Shared polling |
| --- | ---: | ---: | ---: |
| Live Java threads | 2,104 | 1,104 | 49 |
| Heap after GC | 1,167 MiB | 1,083 MiB | 1,047 MiB |
| Peak RSS | 2,906 MiB | 2,913 MiB | 2,350 MiB |
| p95 age | 950 ms | 959 ms | 952 ms |

The agents above advertised zero asset storage. The [shared polling runs](POLLING.md)
also cover periodic inventory requests using the OPC UA module pools.

The follower releases the initial snapshot before polling for samples.
In a separate heap histogram with one 100,000-position device, the original
follower retained 100,000 observations between polls. The intermediate build retained
none. The binding now uses the type definition map as its node ID index
and shares the immutable minimum sampling interval across variables.
Peak RSS varies with GC timing and startup concurrency.

## Update rate and freshness

The follower schedules the next poll after catching up. While behind, it
requests pages of up to 1,024 observations without that delay. Compare the applied rate with
the offered rate and check the age of the last applied sequence. A connected
agent can be behind. If the cursor falls outside the agent's buffer, the
follower resynchronizes from current and can miss intermediate observations.

The following rate sweep used the earlier dedicated follower. Each of 100
agents had 100 positions. The poll delay was one second.

| Offered observations/s | Applied observations/s | Java CPU cores | Generator CPU cores | p95 age |
| ---: | ---: | ---: | ---: | ---: |
| 10,000 | 9,993 | 0.12 | — | 965 ms |
| 100,000 | 100,814 | 0.22 | 0.05 | 970 ms |
| 500,000 | 504,262 | 0.94 | 0.17 | 953 ms |
| 1,000,000 | 1,005,703 | 1.58 | 0.35 | 959 ms |
| 2,000,000 | 2,043,378 | 2.62 | 0.63 | 947 ms |
| 4,000,000 | 3,458,289 | 5.00 | 0.99 | 3,040 ms |

The single-threaded generator saturated at the highest rate. This run cannot
establish the runtime's maximum throughput. Distribution matters too. One
agent at 250,000 observations/s kept p95 age under a second. At 600,000/s
it overran the simulated buffer, logged `ContinuityException: Buffer overrun`
and reported `Bad_NoCommunication` on `NextSequence` during recovery.

With shared polling on 1,000 agents at 100 positions and 100 observations/s
each, reducing the poll delay from 1,000 to 100 ms cut p95 age from 952 to
99 ms and increased Java CPU use from 0.53 to 1.89 cores. Shorter intervals cost
more HTTP requests even when the same number of observations arrive.

## How to read the measurements

* [run.py](run.py) derives the latest sequence from wall time independently
  of polling. Each value equals its sequence number. The XML timestamp is
  fixed. The simulator advertises a one-million-observation buffer.
* [Scale.java](Scale.java) measures registration through the last successful
  current snapshot after Milo starts. It allows 90 seconds to connect. It warms
  up for three seconds, requests a full GC, records heap usage and allows two
  polling intervals for catch-up. Linux peak RSS includes JVM startup and native
  memory. It excludes the Python process.
* Over a 10-second window by default, the harness reads each Milo
  `NextSequence` every 100 ms. Lag is wall time minus the production time of
  the preceding sequence. The 95th percentile pools all samples from agents
  without an artificial delay.
  This measures freshness in the address space. Client-side publishing and
  queuing would add latency.
* Throughput is the sum of cursor advances divided by elapsed time. Polls
  straddling the window can move short runs above or below the offered rate.
  The harness checks that every cursor advances, every agent is connected
  at the end, a representative position per agent has the expected update
  or a newer one, and each agent requested current only once.
* CPU cores equal process CPU time divided by elapsed time. Java CPU covers
  the measurement window. Python CPU spans the first through last sample
  request. The simulator has a single event loop, so a value near one core
  can indicate generator saturation.
* The standalone server separately limits monitored items to 100,000 overall
  and 25,000 per session. Those limits do not restrict upstream model size.
