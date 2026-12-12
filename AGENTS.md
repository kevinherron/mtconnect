# MTConnect

This Java 17 Maven project reads data from MTConnect agents. The standalone
server and Ignition driver use Eclipse Milo to expose that data over OPC UA.
OPC UA clients can read and subscribe to MTConnect values but cannot write them.

## Where to make changes

- [mtconnect-client](docs/client.md) owns HTTP, XML parsing, streaming and recovery.
  Keep it free of runtime dependencies. Preserve namespace-qualified vendor data
  across MTConnect versions.
- [mtconnect-opc-ua](docs/binding.md) maps devices, observations, assets and
  conditions into Milo. Resolve namespace indexes by URI at runtime. The indexes
  in the bundled NodeSet are local to that file.
- [mtconnect-core](docs/core.md) owns agent configuration, clients and binding
  lifecycle for both hosts. Keep filesystem, environment and Ignition APIs in
  the hosts. The host owns the Milo server.
- [mtconnect-server](docs/server.md) owns standalone configuration, endpoints,
  certificates and distribution packaging.
- [mtconnect-ignition](docs/ignition.md) keeps Gateway integration in `gateway/`
  and module packaging in `build/`. Keep shared code compatible with the Milo
  version Ignition supplies.

## Build and test

Run commands from the repository root. Review [.mise.toml](.mise.toml) before
running `mise trust` and `mise install` for the pinned JDK and Maven versions.
The architecture check also needs Python 3.

Cover behavior changes with JUnit 5 tests in the affected module. Use fixtures
or loopback servers so the default build stays independent of Docker and public
agents.

For a focused build, use `mise exec -- mvn -pl mtconnect-opc-ua -am verify`.
Replace the module name as needed. `-am` includes the module's prerequisites.
Run the full build to catch regressions in downstream modules.

Run `mise exec -- mvn spotless:apply` to format Java with Google Java Format.
To reproduce [CI](.github/workflows/build.yml), run these commands in order.

```sh
mise exec -- mvn -B -ntp clean verify
mise exec -- python3 .github/scripts/check_architecture.py
mise exec -- java -cp mtconnect-client/target/classes interop/VerifyAgents.java --offline
```

`verify` checks formatting, runs tests and verifies both distributions. Maven
resolves the Ignition SDK from Inductive Automation's Nexus. The Python script
checks production dependencies with the JDK's `jdeps` and `javap` tools.
The last command replays saved XML captures against the compiled client.

## OPC UA model and mapping

In `com.kevinherron.opcua.mtconnect`, the generator owns `MtConnectNodeIds*.java`
and the `model/` subtree. Keep handwritten code outside those paths.
`MtConnectNamespace.java` is handwritten. Native MTConnect XML schema changes
alone do not require OPC UA regeneration.

For NodeSet or generator changes, follow [model maintenance](docs/maintenance.md).
Run `mise exec -- bash codegen/regenerate.sh --check` to detect drift. Omitting
`--check` replaces generated sources and removes obsolete files. Only regeneration
and drift checks require the private `opc-ua-codegen2` checkout.

When changing mapping behavior, update the [coverage matrix](docs/coverage.md)
and relevant tests. Run the [full simulation](interop/comprehensive/README.md)
only in an isolated Compose project. It modifies assets and restarts a container.
Use the [read-only verifier](interop/comprehensive/VERIFIER.md) for existing hosts.
Keep captures under an ignored `target/` directory. Check new fixtures for
credentials, equipment identifiers and redistribution rights before tracking them.

For optional desktop checks with Nova, the private Swing OPC UA client, follow
the [desktop guide](interop/desktop/README.md). Both labs use
[run-ui](interop/desktop/run-ui) to run the pinned `ui-sandbox` CLI through
mise. Run `interop/desktop/ui config check` to verify the setup.
