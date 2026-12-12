# MTConnect driver for Ignition

Create one device connection per MTConnect agent. The Gateway uses HTTP(S)
to read all devices reported by that agent. Clients browse and subscribe through
Ignition's OPC UA server. The Gateway controls endpoints, certificates,
authentication and security policies. The driver is read-only. Its [Gateway
integration](#lifecycle-and-compatibility) uses internal APIs from Ignition
8.3.11. Check compatibility before upgrading.

## Build and install

### Download a signed module

Download `MTConnect-Driver-signed.modl` from
[GitHub Releases](https://github.com/kevinherron/mtconnect/releases) or extract
it from a [manual workflow artifact](../README.md#downloads).
Then [install the module on a Gateway](#install-on-a-gateway).

### Signing secrets

Before running [Build distributions](../.github/workflows/publish.yml)
for the first time, configure these repository secrets under
**Settings → Secrets and variables → Actions**.

| Secret | Value |
| --- | --- |
| `CODESIGN_PFX` | Base64-encoded PKCS#12 keystore with the RSA private key under alias `codesign` |
| `CODESIGN_P7B` | Base64-encoded PKCS#7 certificate chain for that key |
| `CODESIGN_PASSWORD` | Password shared by the keystore and private key |

Only manual builds and [release tags](../README.md#publish-a-release)
use the signing secrets. Branch pushes and pull requests run the regular build.

### Local development build

The [full build](../README.md#build-and-test) includes the driver. After
setting up mise, you can also build just the driver and its prerequisites
from the checkout root. Maven downloads the SDK and OPC UA dependencies from
[Inductive Automation's Nexus](../mtconnect-ignition/pom.xml). You need a
Gateway only to install and run the driver.

```sh
mise exec -- mvn -B -ntp -pl :mtconnect-ignition-build -am clean verify
unzip -l mtconnect-ignition/build/target/MTConnect-Driver-unsigned.modl
```

### Test in a disposable Gateway

The [Docker integration tests](gateway-tests.md) build the unsigned module,
commission Ignition and verify the driver through the Gateway API, external
OPC UA sessions and subscribed OPC tags. Run them from the repository root.

```sh
mise exec -- mvn -B -ntp -Pgateway-tests -pl :mtconnect-ignition-gateway-tests -am clean verify
```

### Install on a Gateway

1. Install and enable the OPC UA module on a Gateway running Ignition 8.3.11.
2. **Use a signed module for deployment.** If you built the unsigned module
   locally, you can allow unsigned modules on an isolated development Gateway
   with the [Gateway configuration parameter](https://www.docs.inductiveautomation.com/docs/8.3/appendix/reference-pages/gateway-configuration-file-reference/gateway-and-gateway-network-parameters)
   `wrapper.java.additional.<unused-number>=-Dignition.allowunsignedmodules=true`
   in `ignition.conf`. Replace the placeholder with an unused number and restart
   the Gateway. This setting allows **all** unsigned modules. Remove it and
   restart after replacing the development module with a signed build or
   uninstalling it.
3. Under **Platform → System → Modules**, follow the
   [module installation procedure](https://www.docs.inductiveautomation.com/docs/8.3/getting-started/installing-and-upgrading/installing-or-upgrading-a-module)
   to upload the `.modl`. Review any trust prompts and verify that **MTConnect Driver**
   is running. The module ID is `com.kevinherron.mtconnect-driver`. The
   module uses the Maven project version, currently `0.1.0-SNAPSHOT`.

## Configure an agent

Open **Connections → Devices → Connections → Create Device Connection**.
Choose **MTConnect Agent**, click **Next**, enter a name such as `Mill` and
configure the connection. The Gateway persists this as an OPC UA device resource.

| Setting | Default | Meaning |
| --- | --- | --- |
| Name | Required | Stable, case-sensitive agent ID. Renaming changes all NodeIds in the subtree. |
| Agent URL | `http://localhost:5000/` | HTTP(S) base URL as seen from the Gateway, including any reverse proxy path. Omit `/probe`, credentials, query and fragment. |
| Authorization | None | Optional embedded or referenced Ignition secret containing the full Authorization header, including its scheme. Requires HTTPS. |
| Poll Interval (ms) | 1000 | Delay between sample requests when caught up. Independent of the OPC UA sampling interval. |
| Timeout (ms) | 15000 | Time to receive headers, including connection setup. The same limit applies separately to the response body. |
| Maximum Document Size (bytes) | 33554432 | Decompressed limit per document, including the probe and asset inventory. |

The numeric fields accept positive integers up to 2,147,483,647. HTTPS uses
the Gateway JVM's HTTP trust configuration. The driver resolves secrets when
the device starts. If resolution fails, correct the secret and restart the device.
Restart it after rotating a credential to use the new value.

For the [local C++ simulator](../interop/README.md#test-three-live-agents),
use `http://127.0.0.1:15000/` from a Gateway on the host. A Gateway on the
simulator's Compose network can use `http://cpp:5000/`. Inside a container,
`localhost` refers to that container. The standalone Compose demo keeps its
agent on a separate network and publishes only the OPC UA port.

## Browse and monitor

In [OPC Quick Client](https://docs.inductiveautomation.com/docs/8.3/ignition-modules/opc-ua#opc-quick-client)
under **Connections → OPC → Quick Client**, open **Ignition OPC UA Server →
MTConnectDevices → Mill**. In an external OPC UA client start at **Objects**.
Ignition's **Devices** branch also points to the same agent folder under the
configured browse path. Both paths resolve to the same nodes.

* Click **[S]** beside **NextSequence** and **Connected** to subscribe.
  Expect **Connected** after the initial model and current snapshot arrive. The Gateway health check uses
  the same connection state. Assets populate separately.
* Expand a device such as **Mazak** and browse its **Components**, observations
  and related types. Under **Mill → Assets**, expand a cutting tool's
  **LifeCycle**. Monitor **ToolLife[MINUTES]** for assembly life or open
  **CuttingItems → CuttingItem[1] → ItemLife[MINUTES]** for an insert.
  These are read-only Double values. Check **CountDirection** and the
  native thresholds before configuring a tag alarm. Available counters
  depend on the tool. See [structured assets](binding.md#structured-assets).
* Resolve namespace indexes by URI on each connection. An example position is
  `nsu=urn:mtconnect:instances;s=agent/Mill/device/Mazak/item/Xabs`.
  Agent name, device UUID and data item ID provide its stable identity.
  Changing the URL or polling interval preserves the path for matching devices.
  See [the binding guide](binding.md) for the type namespace, escaping rules,
  references, sampling, conditions and mapping limits.

### Permissions and events

The driver uses the device's configured OPC UA role mappings. If the device has
no mappings, the driver consults the current Gateway defaults whenever it checks
permissions for reads, sampling or events. Changes to the defaults apply to
existing nodes and monitored items. Periodic items pick up changes at their next
sample. Even when a value is stationary, the module checks once a second for
a new access-control configuration and resamples zero-interval items on change.
Reads and event delivery consult the live mappings directly. Values are read-only.

Subscribe directly to a device or component for events subject to that device's
read permissions. The server notifier broadcasts to all sessions, so the driver
forwards events there only for devices readable by both Anonymous and
AuthenticatedUser. The driver leaves the server-wide ConditionRefresh and
ConditionRefresh2 handlers untouched. Clients can receive live events, but
the driver does not provide a server-wide replay of retained MTConnect
conditions in Ignition.

### Troubleshooting

* **Error resolving authorization** means the Gateway could not resolve the
  configured secret. Check the secret provider and reference, then restart
  the device.
* **Disconnected** means observation synchronization failed. Check the
  Gateway logs for the agent ID. From the Gateway's network, verify the
  base URL, HTTPS trust and authorization for the agent.
* **Connected** reflects observation polling. Check **AssetCount** quality
  independently if the Assets folder is empty or its values have bad quality.

### Verify a connection

To check a deployment, subscribe to a changing value and compare its source
timestamp with the agent's `current` response. For a stationary test agent,
use the [read-only verifier](../interop/comprehensive/VERIFIER.md) to compare
the device tree, observations and assets with the Gateway's OPC UA endpoint.

On a disposable Gateway, test default permissions with two devices. Let one
inherit the defaults and grant the other explicit anonymous read access.
Monitor **Connected** anonymously on both. Restrict the defaults to Operator
and then restore them. Only the first device should report
`Bad_UserAccessDenied` and return to Good. Restart OPC UA, reconnect and
repeat the check.

### Check a cutting tool subscription

For a read-only check, run the [mill fixture](../interop/mill/README.md)
on the Gateway host and point a connection named `Mill` at
`http://127.0.0.1:15003/`. In Quick Client subscribe
to **Mill → Assets → CuttingTool[EM-12] → LifeCycle → ToolLife[MINUTES]**.
The address is
`nsu=urn:mtconnect:instances;s=agent/Mill/asset/EM-12/LifeCycle/ToolLife/MINUTES`.
Check **Initial** (120), **Limit** (10), **CountDirection** (DOWN) and
**EngineeringUnits** (min).

The fixture serves a fixed [tool](../interop/mill/tool.xml) with 86 minutes
remaining. Its step commands change observations only.

The following recovery check requires a disposable Gateway and a separate
test agent that can modify assets. Start with the same tool, supply a new
timestamp, report 72 minutes and emit an asset change. Remove and re-add the
tool, then stop and restore the agent. Leave the subscription in place.

In a test on Ignition 8.3.11, Quick Client showed the updated value and
retained the last displayed number with bad quality during removal and
disconnection. Use **Quality** to decide
whether a value is current. An external UA client received a null value with
`Bad_NodeIdUnknown` on removal and `Bad_NoCommunication` on connection loss.
Re-addition and recovery each restored a Good Double with the asset timestamp.

## Lifecycle and compatibility

The [shared runtime](core.md) maintains one binding across all configured
devices on the current server. Editing, disabling or deleting a connection closes
only its registration. During a network outage the affected values report
`Bad_NoCommunication`. The client automatically probes and synchronizes again.
Disabling or deleting removes the folder and readings can return `Bad_NodeIdUnknown`.

Ignition can create replacement devices before it notifies restart listeners.
The first device or the module hook binds the new server. Polling waits for the
startup or restart callback. The runtime restores the monitored items Ignition
keeps alive, including zero-interval items. If a namespace index changes, the
runtime logs a warning and skips the affected items to avoid sampling a different
namespace. Recreate those items by URI. External OPC UA sessions must reconnect
and recreate subscriptions after a server restart.

The module bundles the driver, client, binding, shared runtime and UA NodeSet
libraries. Ignition supplies the SDK, OPC UA module, Milo, logging and JAXB.
The build uses Milo 1.1.8. Ignition 8.3.11 supplies Milo 1.1.7 at runtime.
Keep the shared code compatible with both.

The public driver API does not support namespace registration. The module hook
uses `OpcUaModule`, `IgnitionOpcUaServer` and `AccessControlConfig` from the
**internal** provided dependency
`com.inductiveautomation.opcua:opc-ua-gateway:10.3.11`. The module descriptor
requires Ignition 8.3.11. A later release may change these APIs, restart ordering
or host libraries. Recheck the dependency versions and run the [Gateway tests](gateway-tests.md)
before upgrading. Shutdown cancels the permission check, removes the restart
listener and closes the runtime. Milo can retain namespace URI slots and type registrations until
server replacement, as described in [the binding lifecycle](binding.md#lifecycle).
