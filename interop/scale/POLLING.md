# Shared polling

Both hosts use the same [runtime](../../docs/core.md). Each registration owns
a cursor, a pending request or wake-up, and retry state. Machines in one
agent's probe share that subscription. A delay, a retry or a network wait
does not reserve a thread.

## Executor ownership

| Work | Standalone | Ignition driver |
| --- | --- | --- |
| JDK HTTP transport | Up to 16 workers | Up to 16 tasks on `OpcUa.SHARED_EXECUTOR` |
| Issue requests, parse XML, update Milo | Eight workers | Up to eight tasks on `OpcUa.SHARED_EXECUTOR` |
| Poll delays, deadlines, retries, inventory triggers | One timer | `OpcUa.SHARED_SCHEDULED_EXECUTOR` |

The standalone runtime owns its pools. The Gateway hook borrows both OPC UA
module pools for its entire lifetime. The module's worker pool can grow on
demand. Separate concurrency limits let HTTP make progress during model
installation. If the host rejects a worker, the caller sees the rejection
and polling can retry. Once all workers are busy, they drain queued tasks
in FIFO order without submitting another worker to the host.

The driver never changes pool policies or shuts down a module pool. The
permission check also uses the module scheduler. When the scheduler retains
canceled tasks, the driver removes its own canceled timers individually.

The [client](../../docs/client.md#transport-and-resource-limits) has three FIFO
queues per polling service with separate limits. Up to 16 probe or current
requests, 128 samples and eight inventories can be outstanding. Each slot
covers dispatch, response buffering, decoding and delivery. Caught-up agents
schedule their next turn. Backlogged agents rejoin the queue after each page.
Callbacks run serially within a subscription. A snapshot or sample advances
the cursor only after the listener accepts it.

The HTTP body subscriber accounts for encoded blocks as they arrive, including
chunked bodies. It fails a request that cannot obtain the next block. Parsing
reads the blocks directly and applies the decoded limit through gzip and
deflate. The service releases the blocks before calling the listener. A
128 MiB aggregate budget accommodates larger configured documents up to their
individual wire limit. XML objects and installed Milo nodes need additional
memory. The [model sizing results](README.md#agent-count-and-model-size)
remain relevant even when the number of threads stays flat.

Closing a subscription cancels its wake-up and HTTP request without
interrupting a shared worker. Each synchronization owns its inventory
requests. Disconnecting or replacing the model cancels those requests.
Only the current synchronization can commit prepared assets. Rebinding
preserves clients and registrations and starts new subscriptions. The
separate `followStream()` API still dedicates a reader to each multipart
stream. Neither host uses it.

## Measurements

These short loopback runs use the [scale fixture and hardware](README.md).
The harness runs the production binding and checks each agent's current
snapshot, cursor advance and position quality. Counts include the entire
Java process. The Ignition mode uses the SDK's module pools with the
standalone Milo libraries in an isolated JVM. It checks that both pools
accept tasks after shutdown and that the scheduler retains no additional
canceled timers. The [Gateway suite](../../docs/gateway-tests.md)
separately exercises configured devices, restarts, permissions, asset replacement
and recovery in Ignition 8.3.11.

At 1,000 agents with 100 positions and 100 observations/s each, the poll delay
was 100 ms. Results use an eight-second measurement window after warm-up.

| Implementation | Live Java threads | Applied observations/s | p95 age | Live heap MiB |
| --- | ---: | ---: | ---: | ---: |
| Previous dedicated follower with shared inventory | 1,104 | 100,269 | 97 ms | 1,083 |
| Standalone | 53 | 100,191 | 99 ms | 1,053 |
| OPC UA module pools | 97 | 100,084 | 99 ms | 1,064 |

For 5,000 smaller agents, each producing 10 observations/s across 10 positions,
the poll delay was one second.

| Host | Live Java threads | Applied observations/s | p95 age | Live heap MiB |
| --- | ---: | ---: | ---: | ---: |
| Standalone | 49 | 49,656 | 995 ms | 709 |
| OPC UA module pools | 94 | 49,908 | 999 ms | 727 |

A separate SDK run with 1,000 agents and empty inventories enabled used
81 threads. Each agent received two inventory requests over 52 seconds of
measurement. The p95 cursor age was 953 ms at a one-second poll delay.
The shared scheduler held zero canceled timers after each of these SDK runs.

## Delayed responses

The simulator sent headers immediately and delayed selected sample bodies
by 500 ms. The table shows p95 age for the other agents. All 100 agents had
100 positions and 100 observations/s, with a 100 ms poll delay. Every agent,
including delayed ones, had to advance.

| Implementation | 24 delayed | 80 delayed |
| --- | ---: | ---: |
| Eight workers making blocking requests in the design spike | 1,453 ms | — |
| Prototype with 64 outstanding requests | 95 ms | 269 ms |
| Standalone | 96 ms | 101 ms |
| OPC UA module pools | 96 ms | 103 ms |

The blocking client can occupy a worker between receiving the headers
and reading the body. Asynchronous buffering removes that wait. Enough slow
peers can still fill every slot in a queue. The sample limit of 128 left
capacity in this test. Size deployments against representative latency,
model sizes, asset payloads and downstream subscriptions.

## Reproduce

Start from the repository root. The SDK case uses the Gateway build's
Surefire classpath. Use the [file descriptor guidance](README.md#run-a-case)
for large runs. Each command starts fresh loopback agents and a new JVM.

```sh
mise exec -- mvn -B -ntp clean verify
for host in standalone ignition; do
  mise exec -- python3 interop/scale/run.py 1000 100 100 --interval 100 --seconds 8 --host "$host"
  mise exec -- python3 interop/scale/run.py 5000 10 10 --seconds 8 --host "$host"
  for slow in 24 80; do
    mise exec -- python3 interop/scale/run.py 100 100 100 --interval 100 --seconds 8 --slow "$slow" --host "$host"
  done
done
mise exec -- python3 interop/scale/run.py 1000 100 100 --assets --seconds 52 --host ignition
```
