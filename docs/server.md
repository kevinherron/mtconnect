# Standalone MTConnect OPC UA server

The server reads one or more MTConnect agents over HTTP(S) and exposes
their devices, observations, conditions and assets through Eclipse Milo.
OPC UA clients can browse, read and subscribe. The server requires Java 17.

## Start the server

Extract `mtconnect-server-dist.zip` and open the extracted `mtconnect-server/`
directory. Keep `lib/` beside `mtconnect-server.jar`. The optional argument is a
writable data directory. It defaults to `./data` under the working directory.

For a **local test** with an agent already listening on
`http://127.0.0.1:15000/`, start with a fresh directory. The default
configuration allows unsecured anonymous access on loopback.

```sh
java -jar mtconnect-server.jar ./data
```

For **deployment**, create a separate directory for each instance. Give the
service account access to the directory and restrict other users' access to
the configuration, private keys and trust lists. Keep this directory across
upgrades. Before first launch, create `server.conf` there with your agent URLs,
advertised hostnames and [security settings](#configuration). For example,
if you configured `/var/lib/mtconnect/server.conf`, run the following command.

```sh
java -jar mtconnect-server.jar /var/lib/mtconnect
```

### Test from a source checkout

From the repository root, follow the build setup in `README.md`. Use Docker
Compose to start only the demo agent and run the server directly with Java.
Leave ports 15000 and 4840 free. Use a fresh data directory to avoid picking
up settings or certificates from another run.

```sh
mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify
docker compose -f interop/compose.yaml up -d --wait cpp
mise exec -- java -jar mtconnect-server/target/mtconnect-server.jar interop/target/java-demo
```

The ZIP is in `mtconnect-server/target/`. To run both services in containers,
see `docs/docker.md` in the checkout.

### Check the local connection

Connect to `opc.tcp://localhost:4840/mtconnect` on the local machine using
anonymous authentication and security policy `None`. Browse **Objects →
MTConnectDevices → cpp** and wait for **Connected** to become true. With
the demo agent, expand **Mazak** or **OKUMA**, then **Components**. The
**Assets** folder populates separately. Stop the server with Ctrl+C. If you
started the demo agent above, stop it with
`docker compose -f interop/compose.yaml stop cpp`.

## Configuration

At startup the server copies its default HOCON file to `server.conf` in the data directory
if absent. Existing settings override the packaged defaults. Lists replace their
defaults, so an `agents` list replaces the demo agent. Restart to reload settings
or rotated secrets. Unknown keys, missing secrets, an unusable keystore or a
port conflict prevent startup. An unreachable agent does not prevent other
agents from connecting.

This example listens on all IPv4 interfaces. Restrict access to the intended
clients. Replace the example hostname and agent URLs. Sessions require an
encrypted channel, a trusted OPC UA client certificate and a username and
password. Set these environment variables in the service manager before launch.

* `UA_READER_PASSWORD` authenticates the OPC UA user `reader`.
* `UA_KEYSTORE_PASSWORD` protects the server's private key. Choose it before
  first launch and retain it for subsequent starts.
* `MILL_AUTHORIZATION` supplies the entire HTTP Authorization value for the
  mill, including the scheme. The washer requires no HTTP credentials.

```hocon
bind-address = "0.0.0.0"
bind-port = 4840
endpoint-hostnames = ["ua.factory.example"]
endpoint-path = "/mtconnect"

security-policies = [Basic256Sha256, Aes256_Sha256_RsaPss]
users = [{ name = "reader", password-env = "UA_READER_PASSWORD" }]
keystore-password-env = "UA_KEYSTORE_PASSWORD"

agents = [
  {
    id = mill
    url = "https://mill.example/agent/"
    authorization-env = "MILL_AUTHORIZATION"
    interval = 500ms
    timeout = 10s
    max-document-bytes = 64MiB
  },
  { id = wash, url = "https://washer.example:5000/" }
]
```

| Setting | Default | Meaning |
| --- | --- | --- |
| `bind-address` | `127.0.0.1` | Local listen address. Use a specific interface where possible. |
| `bind-port` | `4840` | TCP port from 1 through 65535. |
| `endpoint-hostnames` | `["localhost","127.0.0.1"]` | DNS names or IP addresses advertised to clients and included in a newly generated certificate. |
| `endpoint-path` | `/mtconnect` | Empty for the root or slash-prefixed segments. Milo reserves the `/discovery` suffix. |
| `security-policies` | `[None, Basic256Sha256]` | Each policy creates an endpoint per advertised host. `Basic256Sha256`, `Aes128_Sha256_RsaOaep` and `Aes256_Sha256_RsaPss` all use SignAndEncrypt. |
| `users` | `[]` | Empty accepts anonymous sessions. Otherwise each user needs a unique `name` and `password-env`. All have the same read access. |
| `keystore-password-env` | Absent | Name of an environment variable holding the existing or initial PKCS#12 password. |
| `agents` | `cpp` at `http://127.0.0.1:15000/` | Nonempty list. Agents share 16 HTTP workers, eight processing workers and a timer. See [sizing examples](../interop/scale/README.md). |

**Remove `None` before exposing the server outside the local lab.** It bypasses
application certificate checks and opens an unencrypted anonymous endpoint.
The server rejects configurations that specify users with `None`. An unsecured
discovery-only endpoint remains available at `/mtconnect/discovery` with the
default path. It cannot create sessions.

### Agent settings

Each agent needs a unique, case-sensitive `id` and an HTTP(S) `url`. Use ASCII
letters, digits, underscores, hyphens or dots for the ID. Changing it changes
every NodeId in the agent's subtree. Include any reverse proxy path in the URL.
Omit credentials, operations such as `/probe`, query parameters and fragments.

* `interval` defaults to 1 second between polls when caught up. A backlog triggers
  consecutive sample requests until the reader catches up.
* `timeout` defaults to 15 seconds. It limits the wait for response headers,
  including connection setup, then applies separately to the response body.
  Both `interval` and `timeout` accept durations from 1 to 2,147,483,647 ms.
* `max-document-bytes` defaults to 32 MiB per decompressed response. Set it
  between 1 and 2,147,483,647 bytes. Allow for the largest probe, current,
  sample or assets document and the heap needed to hold the parsed model.
* `authorization-env` requires HTTPS. Unset or blank referenced variables fail startup.
  HTTPS uses the JVM trust store, separate from OPC UA trust. For a private CA, configure
  a JVM trust store with `-Djavax.net.ssl.trustStore=/path/to/truststore.p12` before `-jar`.

## Certificates and trust

Paths below are relative to the data directory.

1. On first start, the server creates `security/certificates.pfx` with a self-signed RSA
   application certificate. The certificate URI identifies this server instance.
   Without `keystore-password-env`, a random password is stored beside it in
   `security/keystore.password`. Protect both files and back them up together.
   Setting a different password does not re-encrypt an existing file.
2. Distribute the public `security/server.der` certificate to clients. Compare its SHA-256
   fingerprint against the server log through a trusted channel.
3. Connect once using SignAndEncrypt. Untrusted client certificates go to
   `security/rejected/`. Verify the client identity and fingerprint out of band before
   moving an approved certificate into `security/pki/trusted/certs/`. Reconnect.
4. For a CA deployment, install trust anchors in `trusted/certs/`, chain issuers in
   `issuer/certs/` and current revocation lists in the corresponding `trusted/crl/`
   and `issuer/crl/` directories under `security/pki/`. Milo watches these directories.
   It checks validity, usage, application URI and revocation. Reconnect clients to
   validate changes. Stop existing sessions if access must be revoked immediately.

To replace an application certificate, stop the server, back up the keystore and install a
PKCS#12 containing a matching 2048–4096 bit RSA private key and certificate chain under
alias `server-rsa-sha256`. The server rejects an existing keystore without this alias.
If `server.der` still exists but the keystore is missing, startup fails to preserve
the existing identity. Restore the backup or provision the replacement keystore.
Use the same password for the file and key. Keep the application URI in a URI subject
alternative name (SAN). Include a DNS or IP SAN for each advertised host.
If an existing certificate omits a hostname, the server logs a warning and
keeps the certificate. Clients can reject the mismatch. Replace the certificate
when hostnames change or before expiry, restart and update client trust. The
server does not implement remote certificate provisioning.

## Monitor the server

A reader synchronizes from probe and current, then requests sample windows from
`nextSequence`. The server logs synchronization and loss of continuity with the agent ID.
The agent folder remains browsable while offline. If observation polling fails, `Connected`
becomes false and readings report `Bad_NoCommunication`. Asset refresh has its
own status. A failed inventory request can give `AssetCount` bad quality while
`Connected` stays true.

Reconnection refreshes the model and snapshot. Stable identifiers let
monitored items follow the same data across an upstream restart. The server
does not persist observations or provide history. Changes during an outage
can be lost. Use quality and source timestamps to assess individual readings.

For time series, request a sampling interval of zero on the observation's Value
and a queue large enough to hold the points between publishes. Check the revised
interval and queue size. Positive intervals sample the latest value and can miss
intermediate points. OPC UA data change filters still apply. Choose
`StatusValueTimestamp` to receive successive identical readings with distinct times.

Subscribe to events on Server for the full installation or a device for its own
subtree. Request `ConditionId` by selecting the NodeId attribute of ConditionType
with an empty browse path. Select `EventId`, `Retain`, `SourceNode`, `Message` and
`Severity` too. After subscribing, call `ConditionType.ConditionRefresh(subscriptionId)`
to receive active conditions between RefreshStart and RefreshEnd. Include these
marker types in the event filter. Use `ConditionRefresh2(subscriptionId, monitoredItemId)`
to refresh just one item. Key active conditions by ConditionId and remove them on
`Retain=false`. A machine can have multiple simultaneous faults.

## Troubleshooting and shutdown

* If `Connected` stays false, check the disconnect warning for the agent ID.
  From the server's network, verify that the base URL serves `probe` and
  `current` as MTConnect XML. Check HTTPS trust and the agent's HTTP credentials.
* If only `AssetCount` has bad quality, check that the agent serves `assets`
  and can return its inventory in one response within the configured size
  and time limits. A probe with `assetBufferSize="0"` disables inventory reads.
* Logs go to standard error. For more binding detail, add
  `-Dorg.slf4j.simpleLogger.log.com.kevinherron.opcua.mtconnect=debug` before `-jar`.
* If Linux reports `User limit of inotify instances reached or too many open files`,
  check the service account's available file descriptors and inotify instances.
  Milo needs a WatchService for its trust directories. Startup fails if it cannot watch them.
* Stop with SIGTERM or Ctrl+C. The shutdown hook closes readers and clients, stops Milo
  and releases trust-list resources. Allow time for sessions and transports to close.
