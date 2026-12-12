# MTConnect

Use the Java 17 client to read machine data from an MTConnect agent over HTTP(S).
To make that data available to OPC UA clients, run the standalone server or
install the Ignition driver. Both use Eclipse Milo to expose devices,
observations, conditions and assets from one or more agents.

Each agent supplies its device model and current readings. The server follows
changes, reconnects after an outage and refreshes the asset inventory separately.
OPC UA clients can browse, read and subscribe. The integration provides no
equipment commands, write-back or historical storage.

| Goal | Start here |
| --- | --- |
| Query an agent or follow a stream from Java | [Java client](docs/client.md) · No runtime dependencies |
| Run an OPC UA server | [Choose a distribution](mtconnect-server/README.md#choose-a-distribution) · [Docker](docs/docker.md) · [Java 17 ZIP](docs/server.md) |
| Connect an agent to Ignition 8.3.11 | [Driver installation and configuration](docs/ignition.md) |
| Add agents to an existing Milo server | [Shared runtime](docs/core.md) or [direct binding](docs/binding.md) for caller-owned HTTP clients |
| Check support for a device, data item or asset | [Compatibility and mapping coverage](docs/coverage.md) |

## Downloads

Each [GitHub release](https://github.com/kevinherron/mtconnect/releases)
includes both distributions.

| File | Use |
| --- | --- |
| `MTConnect-Driver-signed.modl` | [Install on an Ignition Gateway](docs/ignition.md#install-on-a-gateway) |
| `mtconnect-server-linux-amd64.tar.gz` | [Run the server on Linux AMD64](docs/docker.md#use-a-published-image) |
| `mtconnect-server-linux-arm64.tar.gz` | [Run the server on Linux ARM64](docs/docker.md#use-a-published-image) |

For a build from a trusted branch or tag, run **[Build distributions](https://github.com/kevinherron/mtconnect/actions/workflows/publish.yml)**
in GitHub Actions. Download the artifacts from the run summary and extract
the ZIP files. Manual runs leave GitHub Releases and GHCR unchanged.

## Try the standalone server with Docker Compose

This local demo builds the server and starts a C++ agent that replays Mazak
and OKUMA recordings. You need a checkout, [mise](https://mise.jdx.dev/),
a current [Docker Engine and Compose plugin](docs/docker.md), a free TCP
port 4840 and an OPC UA client. To try the client without Docker, use the [Java example](docs/client.md)
with the included Python mill.

Review [.mise.toml](.mise.toml) before trusting it. Run these commands from
the repository root.

```sh
mise trust
mise install
mise exec -- mvn -B -ntp -pl mtconnect-server -am clean verify
docker compose -f interop/compose-server.yaml up -d --build --wait
```

Connect to `opc.tcp://localhost:4840/mtconnect` with anonymous access and
security policy `None`. **Use this unsecured endpoint only in a local lab.**
Compose publishes it on host loopback. The agent is on the Compose network.

1. Browse **Objects → MTConnectDevices → cpp**. Wait for **Connected** to
   become true. The port can open before the first readings arrive.
2. Open **Mazak → Components** and subscribe to a position or feed rate.
3. Browse **cpp → Assets** for cutting tools. Open a tool's **LifeCycle** to
   monitor a counter or expand **CuttingItems** for [item life and measurements](docs/binding.md#structured-assets).

If **Connected** stays false, check the server and agent logs with
`docker compose -f interop/compose-server.yaml logs server cpp`. Stop the
demo with `docker compose -f interop/compose-server.yaml down` before
starting another server on port 4840.

To [connect your own agent](docs/docker.md#connect-your-own-agent), use the
image's encrypted endpoint and configure certificate trust. The demo overrides
the image's security settings.

## Compatibility

The client preserves namespace-qualified vendor data. [Parser tests](docs/client.md#native-specification-coverage)
exercise common XML structures from MTConnect 1.0 through 2.8. The
[interop lab](interop/README.md#test-three-live-agents) exercises selected
operations against C++ and .NET agents serving XML 1.3, 2.3 and 2.7.

The OPC UA binding targets OPC 30070-1 release 2.00 with errata 2.00.01 and
Amendment 1. Some newer native features have no companion type. The
[browsable asset inventory](docs/coverage.md#asset-mapping) is a project
extension. This project is under development and makes no certification claim.

## Build and test

From the repository root, review [.mise.toml](.mise.toml), then run
`mise trust` and `mise install` once to install the pinned JDK and Maven.
The [CI checks](.github/workflows/build.yml) also use Python 3.
The full build resolves the Ignition SDK from Inductive Automation's Nexus.
All three checks run without a Gateway, Docker or a public agent.

```sh
mise exec -- mvn -B -ntp clean verify
mise exec -- python3 .github/scripts/check_architecture.py
mise exec -- java -cp mtconnect-client/target/classes interop/VerifyAgents.java --offline
```

Maven checks formatting, runs unit and integration tests and verifies both
distributions. The remaining commands check module dependencies and replay
four saved XML responses.

The optional [Ignition Gateway tests](docs/gateway-tests.md) install the built
module in Docker and check device configuration, OPC UA, tags and recovery.
They include separate live-agent, six-station simulation and soak runs.

| Output | Path |
| --- | --- |
| Standalone server, libraries and [operator guide](docs/server.md) | `mtconnect-server/target/mtconnect-server-dist.zip` |
| Unsigned Ignition development module | `mtconnect-ignition/build/target/MTConnect-Driver-unsigned.modl` |

To install just the Java library and its parent POM in your local Maven
repository, run `mise exec -- mvn -pl mtconnect-client -am clean install`.
The library coordinates are `com.kevinherron.mtconnect:mtconnect-client:0.1.0-SNAPSHOT`.
Use `mtconnect-core` or `mtconnect-opc-ua` in place of `mtconnect-client`
to include the corresponding Milo integration.

## Publish a release

Configure the [signing secrets](docs/ignition.md#signing-secrets) before the
first distribution build. Push a new tag in the form `vMAJOR.MINOR.PATCH`
on a trusted commit. For example, `v1.2.3` sets the Maven and Ignition
versions to `1.2.3` in the runner's checkout.

The [workflow](.github/workflows/publish.yml) runs the full verification
suite and attaches the signed module and both Docker archives to the GitHub
release. It publishes both images under one GHCR tag, such as
`ghcr.io/kevinherron/mtconnect-server:1.2.3`. Docker selects the image for
the host architecture.
After the first push, [set the package visibility](https://docs.github.com/en/packages/learn-github-packages/configuring-a-packages-access-control-and-visibility)
to public to allow anonymous pulls.

## Contributing

See [AGENTS.md](AGENTS.md) for module boundaries, focused builds and test
conventions. Format Java with `mise exec -- mvn spotless:apply`. The
[interoperability guide](interop/README.md) covers local simulators and
checks against a running server. The generated OPC UA model is checked in.
Only [regeneration and drift checks](docs/maintenance.md) need the private
generator.

## License

This project's code is licensed under the [MIT License](LICENSE).
The [MTConnect OPC UA NodeSet](mtconnect-opc-ua/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml)
retains its OPC Foundation MIT License 1.00. See [NOTICE](NOTICE) for
third-party license and source information.
