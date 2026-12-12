# Optional desktop checks

You can browse either lab with any OPC UA client. These Linux helpers automate
Nova, a private Swing client, with [ui-sandbox](https://github.com/digitalpetri/ui-sandbox).
All automated interoperability tests work without either tool.

Export `NOVA_HOME` as the absolute path to your Nova checkout. Use Nova's
pinned JDK for its Gradle build. The MTConnect modules and server run on Java 17.
On first use, [run-ui](run-ui) uses mise to install ui-sandbox 0.1.0, which
includes the Swing agent. Check the [host requirements](https://github.com/digitalpetri/ui-sandbox/blob/v0.1.0/docs/install.md)
and verify the setup with `interop/desktop/ui config check`.

Start the [three-agent lab](../README.md#test-three-live-agents) or
[isolated simulation](../comprehensive/README.md#run-the-simulation) first.
Keep the Compose project name and port overrides in the server's shell.

For the three-agent lab, run `interop/desktop/launch` from
the repository root. It builds Nova and prints the desktop URL.
For the [six-agent simulation](../comprehensive/README.md), build Nova
and start a separate desktop instead.

```sh
(cd "$NOVA_HOME" && mise exec -- ./gradlew :nova-app:sandboxStage)
interop/comprehensive/desktop launch
```

The desktop container needs a reachable UA endpoint. On an isolated development
host, get the bridge address with the following command.

```sh
bridge="$(docker network inspect bridge --format '{{ (index .IPAM.Config 0).Gateway }}')"
```

Binding to the bridge makes the anonymous, unencrypted endpoint reachable
by other containers on that bridge. Use only an isolated development host. For the
three-agent lab, set `MTCONNECT_BIND_ADDRESS="$bridge"` on the lab server
command and connect to `opc.tcp://host.docker.internal:4840/mtconnect`.
For the simulation, run the following command from the checkout root.

```sh
mise exec -- python3 interop/comprehensive/lab.py --address "$bridge" --port 26486
```

Connect to `opc.tcp://host.docker.internal:26486/mtconnect`.
[nova.py](../comprehensive/nova.py) can drive the simulation desktop.

Stop the server with Ctrl+C. Run `interop/desktop/ui down` or
`interop/comprehensive/desktop down` for the desktop you started.
Stop the lab separately with the Compose command in its guide.

## Use a local ui-sandbox build

To test changes to ui-sandbox, export `UI_SANDBOX_HOME` as the absolute path
to your checkout and build its Swing agent before launching either desktop.
Both helpers use `$UI_SANDBOX_HOME/bin/ui` until you unset the variable.

```sh
(cd "$UI_SANDBOX_HOME" && mise exec -- ./gradlew :swing-agent:agent:agentInstall)
```
