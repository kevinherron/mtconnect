# Compare a native snapshot with a UA endpoint

Run from the repository root with [uv](https://docs.astral.sh/uv/) and
Python 3.11 or newer. The scripts pin asyncua 2.2.0. You can check an
existing host without building the server locally.

## Read-only comparison for either host

Keep the device model, readings and assets stationary during the comparison.
A moving sequence can make two correct snapshots disagree. For a local test,
[start the controlled mill and server](../mill/README.md) and leave the
mill at `ready`.

```sh
uv run interop/comprehensive/verify.py \
  --host standalone --scenario held \
  --endpoint opc.tcp://127.0.0.1:14840/mtconnect \
  --agent fixture=http://127.0.0.1:15003 \
  --output interop/target/mill-held
```

Supply the exact agent ID configured on the host, including spaces and case.
Point the URL at the same native agent that the host follows. The verifier
fetches `probe`, `current` and `assets` once each without authentication or
filters. It uses a 15-second socket timeout and a 32 MiB limit per response.
The default assets page must contain the full inventory. The verifier treats
a missing `assetCount` as zero.

`--host` and `--scenario` label the capture. Repeat `--agent` to select more
agents, as in this example for the [isolated lab server](README.md#browse-the-simulation)
with two stationary sources.

```sh
uv run interop/comprehensive/verify.py \
  --host standalone --scenario held \
  --endpoint opc.tcp://127.0.0.1:26484/mtconnect \
  --agent reference=http://127.0.0.1:26500 \
  --agent modern=http://127.0.0.1:26501 \
  --output interop/target/held
```

For Ignition, set `AGENT_ID` to the driver's configured ID, `NATIVE_URL` to
the agent base URL and `UA_ENDPOINT` to the Gateway's OPC UA endpoint. Set
`CLIENT_CERT` and `CLIENT_KEY` to the paths of the trusted client application
certificate and its private key. The certificate's URI must match the asyncua
client's application URI (`urn:example.org:FreeOpcUa:opcua-asyncio`). Set
`SERVER_CERT` to the path of an independently verified server certificate.
Use a read-only `UA_USER` and export `MTVERIFY_PASSWORD` from your secret
store. A standalone capture establishes results only for that host.

```sh
uv run interop/comprehensive/verify.py \
  --host ignition --scenario held \
  --endpoint "$UA_ENDPOINT" --agent "$AGENT_ID=$NATIVE_URL" \
  --root 'nsu=urn:mtconnect:instances;s=devices' \
  --security "Basic256Sha256,SignAndEncrypt,$CLIENT_CERT,$CLIENT_KEY,$SERVER_CERT" \
  --user "$UA_USER" --password-env MTVERIFY_PASSWORD \
  --output interop/target/ignition-held
```

* The default root is `devices` in `urn:mtconnect:instances`. Omitting `--root`
  also checks the edge from Objects. Supply a folder that directly organizes
  the agent when entering through another host path. A runtime `ns=INDEX;s=...`
  works too. Prefer `nsu=URI;s=...` across sessions.
* Runtime indexes come from NamespaceArray. Defaults use the pinned NodeSet's
  model URI and the instance URI above. Explicit `--model-uri` and
  `--instance-uri` override lookup. The same mapping expectations apply.
* Anonymous sessions omit `--user`. Credentials require SignAndEncrypt.
  Use HTTP or HTTPS base URLs without credentials for native reads.
  The client uses HTTP GET and UA Read, Browse and BrowseNext. It checks
  AccessLevel and UserAccessLevel without sending writes or control requests.
* For an existing connected asyncua client, import `audit` from `verify` and call
  `await audit(client, {agent_id: native_url}, output_path, host="ignition", scenario="held", root=root)`.
  Supply a pathlib Path. The result is the array of comparisons. Call
  `results(records)` for CLI-style failure handling.

Use a fresh output directory for each run to avoid overwriting files.
Keep captures private if the source contains production data.

`capture.json` records host, endpoint, scenario, time, model revision, NodeSet
hash, namespace table and native identities. A completed run has
`complete: true`. Inspect `checks.json` for expected and observed values,
runtime NodeIds, check status, source IDs and vocabulary keys. The native XML
files preserve the exact responses. A failed comparison or incomplete run exits
nonzero. Completion alone does not establish success.

## How to read the evidence

The client waits for Connected, a matching InstanceId and a committed
NextSequence at least as high as the native snapshot. AssetCount has a separate
bounded wait. The final comparison requires exact NextSequence equality.
Ongoing changes can invalidate a capture. Hold the source before repeating it.

`catalog.py` reads the published XML, unit table and reconciled native names.
`expectations.py` builds the graph from the HTTP documents and the
[host policies](../../docs/binding.md). The checks compare published declarations
separately from live instances, references in both directions, property types
and values, native timestamps and statuses. Server timestamps must be present
without imposing a shared clock. The binary decoder checks the encoding ID,
field order, message mask and payload length. XML fingerprints ignore prefix,
indentation and attribute order. Unexpected children and duplicate edges are
checked within the selected MTConnect subtree. Unknown, unreachable NodeIds
cannot be enumerated through Browse.

The verifier checks the project asset type hierarchy separately from the
published companion catalog. It compares asset identities, device references,
local tool archetype links and XML. The structured comparisons cover the
fields exercised by the mill and C++ simulation, including tool and cutting
item statuses, locations, counters, selected measurements and raw material
form. `Asset field value` rows compare the wire Variant type, value, quality
and native asset timestamp. Read-only access and metadata have separate rows.
`Other asset elements` and `Other asset attributes` list skipped fields
outside this projection. Measurements use the native code when supplied and
compare explicit units, bounds and EURange when both valid bounds are present.
The verifier checks missing and duplicate links for the projected fields on
those parents. The XML comparison still covers the entire asset.

The following distinctions matter when comparing runs.

* Live enum indexes retain holes. Published EnumStrings follow NodeSet order.
  UNAVAILABLE exercises BadNotConnected, including availability itself.
* A snapshot checks the final time-series point. The separate behavior suite
  checks ordered delivery. The same suite tests duplicate sibling names.
  Both voltages keep `Voltage[supply]` under §8.3.3. Native IDs `front` and
  `rear` distinguish them. A source containing only the name fails to resolve.
* The controlled fixture exercises legacy `version` independently of
  `mtconnectVersion`, deprecated component sampleRate and partially populated
  observations. It also includes deliberately invalid inputs.
* ORIENTATION as a SAMPLE with DEGREE_3D produces a vector. The unknown unit
  uses the original token and unit ID −1. ROTATION as an EVENT retains a
  string and a raw Units property in the companion namespace. This extra
  property is a bridge policy outside the published MTStringEventType.

Run `uv run interop/comprehensive/test_verify.py` for local controls including
corrupt payloads, wrong encoding, timestamp and index errors, ambiguous IDs,
duplicate references and a vendor token colliding with a native type.

## Isolated simulation only

Run the following commands only against your own [simulation](README.md#run-the-simulation)
with [lab.py](README.md#browse-the-simulation) running. Both scripts change
the reference and modern stations through the adapter control port **without
checking the Compose project**. Verify the port assignments first. Use the
same environment as the lab, including any overrides for `MTC_CONTROL_PORT`,
`MTC_REFERENCE_PORT` and `MTC_MODERN_PORT`.

```sh
uv run interop/comprehensive/prepare.py --endpoint opc.tcp://127.0.0.1:26484/mtconnect
# Run the read-only comparison above while the sources are held.
uv run interop/comprehensive/enum_sweep.py \
  --endpoint opc.tcp://127.0.0.1:26484/mtconnect --output interop/target/sweep
```

Preparation resets reference and modern. It sends asset, material, modify,
remove, asset and modify to modern, leaving cutting tool EM-12 at life 72
and raw material RM-1. It waits for native inventory and UA hashes. The sweep
steps through each source plan, compares actual native labels and UA values,
and resets each source in a finally block. See `enum-capture.json`,
`enum-checks.json` and the per-step XML files. Repeat preparation for a new
held run.

### Verify delivery through subscriptions

Run immediately after the enum sweep and before the C++ agent transitions.
The same private stations must still be reserved. Set `COMPOSE_PROJECT_NAME`
if using a custom project. The script checks the Compose project, checkout and
loopback port bindings of the adapter and both source containers.

```sh
uv run interop/comprehensive/subscriptions.py \
  --project "${COMPOSE_PROJECT_NAME:-mtverify-interop}" \
  --endpoint opc.tcp://127.0.0.1:26484/mtconnect --output interop/target/sweep
```

The client requests StatusValue, reporting mode, zero sampling interval,
eight queue entries and a 100 ms publishing interval. It drains initial reports,
changes scalar, string, message and vector inputs, advances the native enum
plans and restores the original inputs. Every credited report comes from a UA
Publish response. The decoder compares the delivered DataValue against the
fresh native observation bearing that adapter command's timestamp.

Restoring availability can emit a counter's initial value before its configured
reading. The reset check retrieves the native sample window so it can verify
both in order. Ordering between different monitored items is unrestricted.
The separate behavior suite covers repeated equal values and time-series
bursts. Consult `subscriptions-capture.json`, `subscriptions-checks.json`
and the corresponding probe, current and sample XML. Each Value row includes
its native sequence, wire timestamp, status and decoded value.
