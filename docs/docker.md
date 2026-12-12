# Run the MTConnect OPC UA server in Docker

The [Dockerfile](../mtconnect-server/Dockerfile)
packages the standalone JAR and its runtime libraries with a Java 17 JRE.
Use a published image to [connect your own agent](#connect-your-own-agent)
or build the demo from source.

## Use a published image

Pull a release from GitHub Container Registry. Docker selects the Linux AMD64
or ARM64 image for your host. Replace `1.2.3` with the release version,
omitting the leading `v`.

```sh
docker pull ghcr.io/kevinherron/mtconnect-server:1.2.3
```

Alternatively, download the archive for your Docker host from
[GitHub Releases](https://github.com/kevinherron/mtconnect/releases)
or extract it from a [manual workflow artifact](../README.md#downloads).

| Linux architecture | Load the image |
| --- | --- |
| AMD64 (`x86_64`) | `docker load --input mtconnect-server-linux-amd64.tar.gz` |
| ARM64 (`aarch64`) | `docker load --input mtconnect-server-linux-arm64.tar.gz` |

Use the image name and tag printed by Docker in place of
`mtconnect-server:local` in the [run commands](#connect-your-own-agent).
Archive tags end in `-amd64` or `-arm64`, for example `1.2.3-arm64`.
Manual builds use `sha-` and the first 12 characters of the commit ID
in place of the release version.

## Try the demo agent

Follow the [build setup](../README.md#build-and-test) for mise. Use a current
Docker Compose plugin that supports `--wait` and [`!reset`](https://docs.docker.com/reference/compose-file/merge/#reset-value).
The demo uses `!reset` to remove the agent's host port.

Docker Engine versions before 28.0.0 can expose [ports published on localhost](https://docs.docker.com/engine/network/port-publishing/#publishing-ports)
to other machines on the same network segment. Use a current engine for the
unsecured demo.

Free port 4840 and run the following commands.

```sh
mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify
docker compose -f interop/compose-server.yaml up -d --build --wait
docker compose -f interop/compose-server.yaml logs -f server
```

Wait for `MTConnect agent cpp synchronized`. Press Ctrl+C to leave the logs.
Connect to `opc.tcp://localhost:4840/mtconnect` with anonymous authentication and
security policy `None`. Browse **Objects → MTConnectDevices → cpp**. Check that
**Connected** is true, then monitor a position under **Mazak → Components**.

The [Compose project](../interop/compose-server.yaml) starts its own copy of the
interop agent. The [demo configuration](../interop/server-docker.conf) uses
`http://cpp:5000/` on the Compose network. Inside the server container,
`localhost` refers to the server itself. Only the OPC UA port is published,
on host loopback. Keep this unsecured configuration confined to the demo.
If startup fails, run `docker compose -f interop/compose-server.yaml ps -a`
and check `docker compose -f interop/compose-server.yaml logs cpp server`.
The agent health check waits for a cutting tool. The server health check
tests the TCP listener. Use **Connected** to check observation polling.

Stop both containers with the following command. The named volume keeps the
demo's certificate and trust lists for next time.

```sh
docker compose -f interop/compose-server.yaml down
```

## Connect your own agent

Stop the demo before reusing port 4840. The demo builds
`mtconnect-server:local`. To build the same image without starting the demo,
run the Maven command above followed by this command.

```sh
docker build -t mtconnect-server:local mtconnect-server
```

The [image configuration](../mtconnect-server/docker/server.conf) requires two
environment variables. Set `MTCONNECT_AGENT_URL` to an agent base URL reachable
from the container. Set `MTCONNECT_HOSTNAME` to the name OPC UA clients will use.
Replace the sample URL with your agent URL, including any proxy path.
Omit credentials, operations such as `/probe`, query parameters and fragments.
This example accepts clients on the Docker host. Use a fresh security volume
for the first run.

```sh
docker run -d --name mtconnect --stop-timeout 30 \
  -p 127.0.0.1:4840:4840 \
  -e MTCONNECT_HOSTNAME=localhost \
  -e MTCONNECT_AGENT_URL=https://mill.example.com/agent/ \
  --mount type=volume,source=mtconnect-security,target=/data/security \
  mtconnect-server:local
docker logs -f mtconnect
```

Connect to `opc.tcp://localhost:4840/mtconnect` with **Basic256Sha256**,
**SignAndEncrypt** and anonymous user authentication. The server requires a
trusted client application certificate. The agent appears under **MTConnectDevices → agent**.

1. Once the endpoint is listening, press Ctrl+C to leave the logs.
   Copy the public certificate with `docker cp mtconnect:/data/security/server.der ./server.der`.
   Compute the SHA-256 digest, for example with `sha256sum server.der` on Linux.
   Check it against the fingerprint in the server log through a trusted channel.
   Trust the matching certificate in your client.
2. Attempt a connection. Run `docker exec mtconnect ls /data/security/rejected`
   to find the rejected client certificate. Substitute its filename for `CLIENT.der`
   in both commands below. Confirm the fingerprint with the client owner through
   a separate trusted channel.

   ```sh
   docker exec mtconnect sha256sum /data/security/rejected/CLIENT.der
   ```

3. If the fingerprint matches, trust the certificate and reconnect.

   ```sh
   docker exec mtconnect mv /data/security/rejected/CLIENT.der /data/security/pki/trusted/certs/
   ```

See [certificates and trust](server.md#certificates-and-trust) for CA setup and renewal.

## Supply a server.conf

For multiple agents, credentials or different policies, save the
[configuration example](server.md#configuration) as `server.conf`. Mount it
read-only at `/data/server.conf`. This replaces the image configuration, so
include `bind-address = "0.0.0.0"`, the advertised hostnames, agents and secure
policies explicitly. Omitted settings fall back to the
[Java defaults](server.md#configuration), which include policy `None`.
The image no longer reads `MTCONNECT_HOSTNAME` or `MTCONNECT_AGENT_URL`
unless your file references them.

Export the three variables referenced in the example. Replace `192.0.2.10` with
the host interface address that clients reach through `ua.factory.example`.
Replace the example hostnames and agent URLs in the file as well.
Users with Docker access can inspect container environment variables.
Restrict access to the Docker daemon and the host.

```sh
docker run -d --name factory-ua --stop-timeout 30 \
  -p 192.0.2.10:4840:4840 \
  --mount "type=bind,source=$PWD/server.conf,target=/data/server.conf,readonly" \
  --mount type=volume,source=factory-security,target=/data/security \
  -e UA_READER_PASSWORD -e UA_KEYSTORE_PASSWORD -e MILL_AUTHORIZATION \
  mtconnect-server:local
```

Keep the published port equal to `bind-port` so clients can use the advertised
endpoint. The container runs as UID and GID 10001. It needs read access to the
configuration and write access to `/data/security`. Give each instance its own
security volume and back it up with the keystore password. Changing the advertised
hostname does not update an existing certificate.

To change settings or upgrade, stop and remove the container with
`docker stop mtconnect` and `docker rm mtconnect` (substitute your container name).
Run it again with the same security volume to retain the server identity.
