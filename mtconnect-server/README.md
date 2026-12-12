# Standalone MTConnect OPC UA server

Expose one or more MTConnect agents over OPC UA. Clients can browse devices,
read observations and subscribe to changes and conditions. All access is read-only.

To try the server without your own equipment, follow the
[Docker Compose quickstart](../README.md#try-the-standalone-server-with-docker-compose).
It starts the server and a C++ agent that replays Mazak and OKUMA recordings.

## Choose a distribution

| Distribution | Default access | Configuration |
| --- | --- | --- |
| [Java 17 ZIP](../docs/server.md) | Host loopback, anonymous, `None` and `Basic256Sha256` | [Development defaults](src/main/resources/default-server.conf) in the data directory |
| [Docker image](../docs/docker.md#connect-your-own-agent) | All container interfaces, anonymous, `Basic256Sha256` | [Image settings](docker/server.conf) from two environment variables |
| [Compose demo](../docs/docker.md#try-the-demo-agent) | Published on host loopback, anonymous, `None` | [Demo override](../interop/server-docker.conf) with the C++ demo agent |

Use `None` only in a local lab. Encrypted endpoints require a trusted client
application certificate even for an anonymous session.

## Build from source

Follow the [build setup](../README.md#build-and-test), then run this command
from the repository root. It verifies the server and creates
`mtconnect-server/target/mtconnect-server-dist.zip`.

```sh
mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify
```

* **Java 17** — Extract the ZIP and follow the included `README.md` to
  [start the server](../docs/server.md#start-the-server). Keep the writable
  data directory and its certificates across upgrades.
* **Docker** — [Build and run the image](../docs/docker.md#connect-your-own-agent)
  with `MTCONNECT_HOSTNAME` and `MTCONNECT_AGENT_URL`. Use a persistent
  volume for `/data/security`. Trust the client and server certificates
  before connecting.

## Connect two agents with Docker

Save this HOCON example as `server.conf` and update the agent URLs. It
accepts anonymous users on an encrypted endpoint. Publish the port on
host loopback for this example.

```hocon
bind-address = "0.0.0.0"
endpoint-hostnames = ["localhost"]
security-policies = [Basic256Sha256]
agents = [
  { id = mill, url = "https://mill.example.com/agent/", interval = 500ms },
  { id = lathe, url = "https://lathe.example.com/" }
]
```

In the [single-agent command](../docs/docker.md#connect-your-own-agent),
replace both `-e` options with
`--mount "type=bind,source=$PWD/server.conf,target=/data/server.conf,readonly"`.
The file replaces the image settings. Recreate the container after changing
settings and reuse its security volume. Keep agent IDs stable because they
appear in OPC UA NodeIds. To require a username and password, follow the
[authenticated example](../docs/docker.md#supply-a-serverconf).

See the [configuration reference](../docs/server.md#configuration) for all
settings and defaults. The [server guide](../docs/server.md) also covers
the Java 17 distribution, certificate renewal and monitoring.
