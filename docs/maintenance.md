# Maintaining the OPC UA model

The build compiles checked-in Java sources. An MTConnect XML schema change
alone requires no regeneration. Use this procedure when changing the OPC UA
NodeSet or generator.

## Inputs and ownership

The [bundled NodeSet](../mtconnect-opc-ua/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml)
comes from the [OPC Foundation](https://github.com/OPCFoundation/UA-Nodeset/tree/latest/MTConnect).
Preserve its license header. Review the model URI, version, identifiers, structures,
enum values, inheritance and modelling rules before replacing the file.

In the [binding package](../mtconnect-opc-ua/src/main/java/com/kevinherron/opcua/mtconnect),
the generator owns `MtConnectNodeIds*.java` and everything under `model/`.
Keep handwritten sources outside those paths. `MtConnectNamespace.java` loads
the XML and registers the generated codecs and server types.

[Generate.java](../codegen/Generate.java) derives symbols from the NodeSet
before merging namespace zero. The separate publisher CSV has different
identifiers. Enumeration types and their `EnumStrings` properties need distinct
IDs. For example, `AvailabilityDataType` is 2198 and its property is 2955.
Resolve generated constants through the server's namespace table. Index 1
is local to the XML file.

## Regenerate or check for drift

Only maintainers regenerating sources or checking drift need access to the
private `opc-ua-codegen2` repository. The [script](../codegen/regenerate.sh)
exports the pinned commit from a local clone into a temporary directory.
It leaves the clone's working tree untouched. The default path is
`../opc-ua-codegen2`. Set `CODEGEN_REPO` to an absolute path to use another clone.

Follow the [build setup](../README.md#build-and-test) and install Bash, Git,
tar and rsync. From the repository root, stage and format the generated Java
files in a temporary directory and compare them with the checkout.

```sh
mise exec -- bash codegen/regenerate.sh --check
```

The check exits nonzero for changed, missing or obsolete files. **Omitting
`--check` replaces generated sources and removes obsolete files.** Review new
files as well as the diff. If the script cannot find the pinned commit, check
`CODEGEN_REPO` and the `revision` in the script before regenerating.

```sh
mise exec -- bash codegen/regenerate.sh
mise exec -- bash codegen/regenerate.sh --check
git status --short -- mtconnect-opc-ua
git diff -- mtconnect-opc-ua
mise exec -- mvn -B -ntp clean verify
```

[CompanionModelTest](../mtconnect-opc-ua/src/test/java/com/kevinherron/opcua/mtconnect/CompanionModelTest.java)
checks published nodes, types and generated constants with an unrelated namespace
already registered. For a generator or Milo upgrade, review the script's version
pins against the [parent POM](../pom.xml). For mapping changes, update the
handwritten binding, tests and [coverage matrix](coverage.md), then run the
[interoperability checks](../interop/README.md).
