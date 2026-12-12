# Java MTConnect client

`mtconnect-client` reads MTConnect XML over HTTP(S) using the JDK 17 HTTP
client and StAX. It has no runtime dependencies. Use one client per agent.
Read a snapshot on demand or [follow changes](#long-running-acquisition)
to keep application state up to date.

Follow the [build setup](../README.md#build-and-test), then install the library
and its parent POM in your local Maven repository from the checkout root.

```sh
mise exec -- mvn -pl mtconnect-client -am clean install
```

Add this dependency to the consuming project's POM.

```xml
<dependency>
  <groupId>com.kevinherron.mtconnect</groupId>
  <artifactId>mtconnect-client</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

## Read a device model and its latest observations

Start the [simulated mill](../interop/mill/README.md) in one terminal with
Python 3.11 or later. It listens on loopback and needs no additional packages.

```sh
python3 interop/mill/agent.py serve
```

Save the following as `ReadMachine.java` in the checkout root. To use your own
agent, replace the base URI. The probe lists data items the agent declares.
The current snapshot gives their latest observations.

```java
import com.kevinherron.mtconnect.*;
import java.net.URI;
import java.time.Duration;

class ReadMachine {
  public static void main(String[] args) throws Exception {
    URI base = URI.create("http://127.0.0.1:15003/");
    try (var client = MtConnectClient.builder(base).timeout(Duration.ofSeconds(15)).build()) {
      Devices model = client.probe();
      System.out.println("MTConnect " + model.schemaVersion());

      for (Component device : model.devices()) {
        device.walk().forEach(component -> {
          for (DataItem item : component.dataItems()) {
            System.out.printf("%s %s %s%n", component.type(), item.id(), item.type());
          }
        });
      }

      Streams snapshot = client.current();
      for (Observation value : snapshot.observations()) {
        System.out.printf("%s %s %s %s%n", value.timestamp(), value.dataItemId(),
            value.type(), value.unavailable() ? "unavailable" : value.value());
      }
    }
  }
}
```

In another terminal, run the example from the checkout root.

```sh
mise exec -- java -cp mtconnect-client/target/classes ReadMachine.java
```

Look for `MTConnect 2.0` and a `PartCount` of `148` in the initial state.
Keep the mill running for the polling example or stop it with Ctrl+C.

## Select devices and observations

Requests block the calling thread and can run concurrently. The client preserves
a gateway prefix such as `https://gateway.example/agents/line1/`. Supply
literal names, IDs and XPath expressions. The client encodes them once. For example,
`client.current(Query.empty().path("//DataItem[@type='POSITION']"))` filters on the
device model at an agent that supports XPath. The simulated mill does not implement XPath
or device selection. On a multi-device agent, pass an immutable query
such as `Query.empty().device("Mazak")` to both `probe` and `current` to
select one device.

| Request | Query methods | Result |
| --- | --- | --- |
| `probe` | `device`, `deviceType` | `Devices`, including Agent when present |
| `current` | `device`, `deviceType`, `path`, `at` | `Streams` snapshot at the selected sequence |
| `sample` | `device`, `deviceType`, `path`, `from`, `to`, `count` | `Streams` window in ascending sequence order, even when count is negative |
| `assets` | `device`, `assetIds`, `type`, `count`, `removed` | `Assets` in agent order |
| `streamCurrent` | current options except `at`, plus `interval` or legacy `frequency` | Pull one current document per read |
| `streamSample` | sample options with positive count, plus `interval` and optional `heartbeat`, or legacy `frequency` | Pull one sample document per read |

Use a name or UUID for `device` and `Device` or `Agent` for `deviceType`.
A negative sample count requires a non-streaming request without `to`.
If you specify both bounds, `to` must exceed `from`.

An asset ID list addresses `/asset/id1;id2`. Inventory uses `/assets`.
`removed(true)` includes removed assets alongside active ones. Both sample and inventory
default to 100 records in modern specifications. Select an explicit count when needed.
A partial inventory cannot establish that a missing asset was removed. Check
`header().assetCount()` and `header().assetBufferSize()` where published. For
`AssetAdded`, `AssetChanged` and `AssetRemoved` events, `observation.assetId()` gives
the affected ID. Refresh the asset using `client.assets(Query.empty().assetIds(id))`
or remove it locally. A restart may discard the entire inventory.

Part 1 §4.1.4 and the 2.8 model reserve 4,294,967,296 (2³²) for unlimited
asset storage. The client preserves this value as `Header.UNLIMITED_ASSET_BUFFER_SIZE`
even though it exceeds the UInt32 range in the header tables and the XML schema limits.
Only `assetBufferSize` has this exception. Keep inventory requests bounded even when
the agent advertises unlimited storage.

## Long-running acquisition

Choose `follow` for polling or `followStream` for an automatically reconnected
multipart sample feed. Both synchronize the entire agent. Keep the returned handle until
shutdown. Save this example as `FollowMachine.java`. It polls the mill
for 30 seconds.

```java
import com.kevinherron.mtconnect.*;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;

class FollowMachine {
  public static void main(String[] args) throws Exception {
    var listener = new AgentListener() {
      public void onModel(Devices model) {
        System.out.println("Agent instance " + model.header().instanceId());
      }

      public void onCurrent(Streams current) {
        System.out.println("Snapshot size " + current.observations().size());
      }

      public void onSample(Streams sample) {
        for (Observation value : sample.observations()) {
          System.out.println(value.dataItemId() + " " + value.value());
        }
      }

      public void onFailure(IOException cause) {
        System.err.println("Resynchronizing after " + cause);
      }
    };

    try (var client = MtConnectClient.builder(URI.create("http://127.0.0.1:15003/")).build();
         var feed = client.follow(Duration.ofMillis(200), listener)) {
      Thread.sleep(30_000);
    }
  }
}
```

Run `mise exec -- java -cp mtconnect-client/target/classes FollowMachine.java`.
Once the snapshot arrives, use a third terminal to run
`python3 interop/mill/agent.py warning`. Look for `system Motor temperature rising`.
Run `python3 interop/mill/agent.py ready` to start a fresh instance. If the
example is still running, expect a failure callback followed by a new snapshot.

For an agent that serves multipart samples, replace the `follow` call with
`client.followStream(Duration.ofMillis(200), Duration.ofSeconds(5), listener)`
and change the URI to the streaming agent's base URL.

### Delivery and recovery

Polling uses asynchronous HTTP and shared workers. Callbacks run serially for
each subscription and may move between threads. A slow callback delays the next
read, so keep any downstream queue bounded. An `IOException` from a data
callback requests resynchronization. An unchecked listener exception terminates
that subscription. Closing the handle cancels only its timer and request.
A callback already running may finish. The multipart `followStream` API retains
one blocking reader per stream. Closing the client cancels all its subscriptions,
requests and streams.

The follower reads probe and current, checks their instance and model identifiers
and validates the snapshot cursor before calling `onModel` and `onCurrent`.
A retained current value may predate the observation buffer. It must still precede
the snapshot cursor. The follower starts sample at the snapshot's
`nextSequence`. It requests the smaller of 1,024 and the advertised buffer
size per page, or 100 if the size is absent. When the header shows a backlog,
the polling reader requests the next page immediately. Empty sample documents
reach `onSample` as heartbeats. The polling form tolerates an agent that rejects
`lastSequence + 1` while idle. It re-requests one earlier observation, verifies
the overlapping sequence and discards it from the typed list. The source XML remains
intact.

An instance or model change, buffer overrun, missing or duplicate sequence,
invalid response, stream termination or transport error triggers `onFailure`.
An empty sample that leaves advertised observations unread is also a failure
for these unfiltered subscriptions. An omitted model timestamp on a heartbeat
does not erase the last advertised model timestamp.
The next attempt starts with a fresh probe and current. Retries use exponential
backoff from 250 ms to 30 seconds, resetting after a successful sample. Device
addition, change and removal events prompt a probe check. Agents without
`deviceModelChangeTime` also get a periodic probe, every minute by default.
Polling supports a custom interval via `follow(pollInterval, probeInterval, listener)`.

Treat `onCurrent` as a replacement for previous state. Recovery prioritizes the latest
state and may miss intermediate events during an outage. Applications requiring
historical replay should persist the pair `(instanceId, nextSequence)`, check it
against the current buffer, and use explicit `sample` windows. Never advance a cursor
using the number of observations returned. Filtered requests can legitimately skip
sequences. Instance and sequence values use `BigInteger` to preserve unsigned values.

### Read a filtered stream

For a filtered multipart feed, pull each document yourself. This fragment
assumes `client` is connected to the [legacy washer](../interop/README.md#test-three-live-agents)
at `http://127.0.0.1:15002/`. The mill does not serve multipart responses.

```java
Query query = Query.empty().device("Wash").interval(Duration.ofMillis(200))
    .heartbeat(Duration.ofSeconds(5));
try (ResponseStream stream = client.streamSample(query)) {
  Streams part = stream.read();
  System.out.println(part.header().nextSequence());
}
```

The caller owns reconnection for this lower-level API. One thread reads a stream.
Another thread can close it to cancel a pending read. Local tests exercise
`multipart/mixed` and `multipart/x-mixed-replace`, quoted boundaries, fragmented
headers and UTF-8, chunked responses and close-delimited HTTP bodies. Each MIME
part must declare its byte length as required by Part 1 §5.1.3.1.

## Data model

`MtConnectXml.parse(InputStream)` decodes any of the four document kinds, including
`Errors`. The caller closes the input stream. Every document retains the source
`XmlElement` and its typed `Header`. Optional attributes without defaults return
null when absent. For example, `validation()` can be null, while `testIndicator()`
defaults to false. The four document classes and their lists are immutable.

- `Component.walk()` traverses the device, components and specializations in preorder.
  `dataItems()`, `compositions()` and `references()` are local to that component.
  Resolve a reading using the agent identity, device UUID and data item ID together.
- `Observation.type()` returns the XML local name. For conditions this is the level
  such as `Warning` or `Fault`. Multiple activations can share a data item.
  `conditionId()` falls back to `nativeCode`. A Normal without either can clear
  multiple activations. The client delivers individual transitions.
- Check `unavailable()` and `quality()` before conversion. `numbers()` handles scalars
  and vectors. `timeSeries(declaration)` validates scalar sample count and rate, then
  anchors the last point to the supplied timestamp. Timestamps use `Instant` with
  excess fractional digits truncated to nanoseconds. The source `XmlElement`
  retains the original timestamp string.
- Keep one `DataSet` per data item for DATA_SET and TABLE. Call
  `state.apply(observation, snapshot || declaration.discrete())`. This applies
  removals and resets, replaces entire changed table rows, clears state on
  UNAVAILABLE, and caps a set at 100,000 entries by default. A custom entry limit
  is available in the constructor. Clear state for items absent from a new snapshot.
- Access specialized asset fields, cutting tool lifecycle, configuration, statistics,
  provenance and extensions through `element()`. Use `name()`, `attributes()` and
  `namespaces()` for qualified names and prefix mappings. `child(String)` and
  `children(String)` select by local name across all namespaces. Check
  `name().getNamespaceURI()` when vendor and standard names overlap.
  `toXml()` serializes a self-contained subtree with inherited namespace bindings.
  The model omits comments, processing instructions and lexical formatting.
  Attribute order can change.

## Transport and resource limits

By default the client uses HTTP/1.1, JDK certificate validation, no redirects and a
30-second timeout. To customize TLS, authentication, proxy or executor, supply a
configured `java.net.http.HttpClient` via `MtConnectClient.builder(base).httpClient(http)`.
The caller owns the injected client and controls its connection timeout and redirects.
For a bearer token, use `header("Authorization", "Bearer " + token)` **only
over HTTPS**. Headers apply to every request. The raw client accepts custom
headers over HTTP too. Keep credentials out of the URI and leave redirects
disabled when sending credentials. [HttpsTest](../mtconnect-client/src/test/java/com/kevinherron/mtconnect/HttpsTest.java)
shows a loopback server with a private trust anchor and a challenge-based JDK
authenticator.

The request timeout covers the wait for response headers, including connection
setup. Each document or multipart read has a separate timeout.
Allow time for heartbeat, network latency and parsing. Incremental consumer time
also counts. The client accepts identity, gzip and zlib-wrapped deflate HTTP bodies.
The client caps each decoded document at 32 MiB by default, adjustable through
`maxDocumentBytes`. It rejects nesting deeper than 128 elements, over 500,000
elements, more than 256 attributes on an element, over 128 in-scope namespace
bindings and multipart headers above 16 KiB. StAX disables DTDs and external
entities. No schema location is dereferenced.

`follow` and `assetsAsync` share a default `PollingService` with eight processing
workers and one timer. Supply `builder.pollingService(service)` to borrow a
service backed by host executors. Configure the HTTP executor separately via
`httpClient`. Keep both available until the clients close. The service admits
up to 16 probe or current requests, 128 samples and eight inventories at once.
A slot covers dispatch through callback completion. Waiting for a slot precedes
the request timeout. Each subscription has at most one queued operation.

These finite asynchronous operations buffer encoded bytes before decoding.
Each wire limit equals the decoded limit plus the larger of 1 KiB and 1/16 of
that limit. A service allows 128 MiB of wire buffers in total, or the requesting
document's wire limit if larger. Exceeding the budget fails that request so
partial bodies cannot hold the budget indefinitely. Decoded objects and Milo
nodes consume additional memory. The body timeout includes waiting for a
processing worker and decoding. Polling recovers through the usual retry path.

Ordinary requests retain one immutable document in memory. For large observation
windows, `readSample(query, consumer)`, `readCurrent(query, consumer)` and
`MtConnectXml.readObservations(input, maxBytes, consumer)` deliver values as StAX
finishes each observation. These callbacks see **wire order**, often grouped by
component. A malformed tail can fail after some observations have been delivered.
The method returns the header when the whole document succeeds.

The following test generates one observation per component and device group without
materializing the input. It reads 110,000 observations in a 32 MiB heap and checks
that 125,000 groups trip the structural limit. The heap setting applies to the forked
test JVM. Retaining a whole document with `parse` needs additional memory.

```sh
mise exec -- mvn -pl mtconnect-client -Dtest=IncrementalParsingTest -DargLine=-Xmx32m test
```

## Handling failures

A request can fail even on HTTP 200. Catch `AgentException` before
`IOException` if you need the HTTP status or the agent's error codes.
If a non-200 response body is truncated or exceeds the size limit,
`AgentException` retains the status and the underlying cause. A body
timeout still raises `HttpTimeoutException`.

| Failure | Observable behavior |
| --- | --- |
| Invalid query combination | `IllegalArgumentException` before sending |
| HTTP status other than 200 or MTConnectError at any status | `AgentException` with `statusCode()` and optional decoded `errors()` |
| Invalid XML, structural limit, malformed required model fields or MIME framing | `MtConnectParseException` |
| Invalid numeric payload or entry delta | Raw value remains readable. Conversion helpers throw `IllegalArgumentException` |
| Sequence, restart or model discontinuity | `ContinuityException` on the follower |
| Deadline, disconnect or termination | `HttpTimeoutException`, `EOFException` or another `IOException` |

## Native specification coverage

Use the [normative model](https://model.mtconnect.org/), [published PDFs](https://docs.mtconnect.org/)
and [XML schemas](https://schemas.mtconnect.org/) together. The 2.8 XMI lists four
Agent query operations and five observation representations, including deprecated
DISCRETE. Detailed rules below follow the complete 2.5 PDF set and earlier Part 1
editions where relevant. Version numbers below describe native MTConnect.

| Native versions | Changes relevant to this client |
| --- | --- |
| 1.0 | `urn:mtconnect.com` namespaces, single Error, samples and events, streaming frequency in milliseconds |
| 1.1 | `urn:mtconnect.org`, Errors grouping, conditions, current at a sequence |
| 1.2–1.3 | Assets and time series, interval replacing frequency, removal notifications and early references |
| 1.4 | Compositions, component and data item references, configurable heartbeat |
| 1.5–1.6 | Data sets and tables, discrete flag, entry and cell definitions, negative sample count in 1.6 |
| 1.7–1.8 | Agent as a device, change timestamp, device lifecycle events and sample upper bound |
| 2.0–2.2 | Model-based revisions, expanded asset vocabulary, hash attributes |
| 2.3–2.5 | Condition activation IDs, quality and validation metadata, device type selection |
| 2.6–2.8 | Further asset metadata, typed entries, open vocabularies and AssetAdded |

The parser accepts unqualified documents and future versioned envelopes with the
recognized root and namespace family. It uses the namespace for the schema version.
`Header.version()` exposes the reported version string. Part 1 defines it in terms of
standard and schema revisions, but deployed agents can report their build version
instead. For example, the reference agent reports 2.8.0.7 with 2.3 XML.
The parser checks required identity, sequence and observation fields without
validating every XSD restriction or vocabulary.
Select operations supported by the target agent. The client does not negotiate down
to an older schema. JSON, proprietary write APIs and SHDR adapter connections are
outside this XML consumer.

[Parser tests](../mtconnect-client/src/test/java/com/kevinherron/mtconnect/MtConnectXmlTest.java)
exercise common synthetic devices, streams and errors with namespace versions
1.0–1.8 and 2.0–2.8, and assets starting at 1.2. The 3.0 case tests how
the parser handles a hypothetical future namespace. The [local agents](../interop/README.md) serve XML
1.3, 2.3 and 2.7. These tests cover common document structures and selected
operations. See the [coverage matrix](coverage.md) for limits.
