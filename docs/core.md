# Shared MTConnect runtime

Use `mtconnect-core` to add agents to a Milo server you own. It manages the
HTTP clients, starts polling when the server is ready and keeps agent settings
across server replacements. The [standalone server](server.md) and
[Ignition driver](ignition.md) both use this API.

| Module | Responsibility |
| --- | --- |
| [mtconnect-client](client.md) | HTTP, XML, probe/current/sample synchronization and reconnects |
| [mtconnect-opc-ua](binding.md) | Companion types, device instances, assets, conditions, diagnostics and monitored items |
| `mtconnect-core` | Agent settings, owned clients, registration handles and one binding on the current Milo server |

A host can call `resampleZeroIntervalItems()` when a change outside MTConnect
affects the value a session can read. For example, Ignition uses it after an
access-control edit. Periodic items keep their sampling schedule. Calls during
startup, server replacement or after shutdown are harmless.

The host reads configuration and resolves secrets. The runtime has no Ignition,
HOCON, filesystem or environment dependencies. Follow the [build setup](../README.md#build-and-test)
and run `mise exec -- mvn -pl mtconnect-core -am clean install` from the checkout
root. Add the runtime to the host application's POM.

```xml
<dependency>
  <groupId>com.kevinherron.mtconnect</groupId>
  <artifactId>mtconnect-core</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

## Using a running server

This example takes a running Milo server and a shutdown signal. It registers
the [simulated mill](../interop/mill/README.md) as `Mill`. The host owns
the server's endpoints, certificates and access controls.

```java
import com.kevinherron.mtconnect.core.AgentConfiguration;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import java.net.URI;
import java.util.concurrent.CountDownLatch;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;

class AgentHost {
  static void serve(OpcUaServer server, CountDownLatch stop) throws InterruptedException {
    try (var runtime = new MtConnectRuntime()) {
      runtime.bind(server);
      runtime.start();

      var config = new AgentConfiguration("Mill", URI.create("http://127.0.0.1:15003/"));
      try (var mill = runtime.register(config)) {
        stop.await();
      }
    }
  }
}
```

The host supplies an ID, an HTTP(S) base URI, and optionally the poll interval,
timeout and maximum decompressed document size. Defaults are 1 second, 15 seconds
and 32 MiB. Both durations must fit in 1 to 2,147,483,647 milliseconds. The
document limit must fit in a positive Java `int`. IDs are case-sensitive, nonblank
and free of control characters. Each host can impose additional naming rules.

Use `AgentConfiguration.parseUrl(value, hasAuthorization)` when reading external
settings. It rejects credentials, queries, fragments and malformed URLs without
echoing the input. The host resolves any secret separately and passes the full
Authorization header value as an `Optional<String>` to
`register(config, authorization, options)`. The runtime requires HTTPS
for credentials and builds one client per registration. Use
`MtConnectBinding.AgentOptions.DEFAULT` unless the host needs an additional
browse parent, node filters or event restrictions.

## Lifecycle and ownership

1. `bind(server)` installs the model and instance namespaces. A host that owns
   the server can do this before starting Milo. Call `installConditionRefresh()`
   between `bind` and `start` only if this runtime owns **all** conditions on
   the server. The [standalone server](server.md#monitor-the-server) opts in.
   Ignition keeps its own refresh handlers.
2. Call `start()` once the server's event factory is ready. Registration is
   allowed before or after this point. A registration creates the client immediately,
   but readers wait for startup. Agents share one JDK HTTP client and one
   [polling service](client.md#transport-and-resource-limits). Each registration
   keeps its own cursor, retry state and cancel handle. See the
   [scalability tests](../interop/scale/README.md) for sizing examples.
3. Read the registration's `state()` for synchronization status. It moves from `CONNECTING` to
   `CONNECTED` after the initial current snapshot. A failed request can move the
   agent to `DISCONNECTED` while the client retries. See the [binding guide](binding.md)
   for value quality and diagnostic properties.
4. Close a handle to stop its reader and cancel its asset refreshes, remove its subtree and
   close its client. To reconfigure, close and register again with the same ID.
   A closed handle reports `STOPPED` and cannot remove a later registration.
5. To replace a server, call `bind(replacement)`, then `start()` when ready.
   Reinstall condition refresh on the replacement before `start()` if applicable.
   The runtime detaches the previous binding and resumes polling and sampling.
   It can restore only monitored items the host kept alive with matching
   namespace indexes. External clients must reconnect and recreate subscriptions.
   The host still owns both Milo servers.
6. Closing the runtime stops all remaining agents and detaches its namespaces.
   Hosts that control shutdown should close the runtime before stopping Milo.
   Only the standalone process releases Milo's shared resources.

The no-argument constructor owns the transport pool, processing pool and timer.
`new MtConnectRuntime(executor, scheduler)` borrows host pools. The runtime
limits HTTP work to 16 concurrent tasks and polling work to eight. It cancels
only its own work on shutdown. The host must keep borrowed pools running
through server replacements and runtime shutdown.

Use the lower-level [binding API](binding.md) directly when the caller needs to
own the HTTP clients or supply custom HTTP transports.
