"""Check production JARs after mvn clean verify, using the same JDK as Maven."""

import subprocess
from pathlib import Path

CLIENT = "mtconnect-client"
BINDING = "mtconnect-opc-ua"
CORE = "mtconnect-core"
GATEWAY = "mtconnect-ignition/gateway"
SERVER = "mtconnect-server"

DRIVER_PACKAGE = "com.kevinherron.ignition.mtconnect."
SERVER_PACKAGE = "com.kevinherron.mtconnect.server."
FORBIDDEN = {
    BINDING: (DRIVER_PACKAGE, SERVER_PACKAGE, "com.kevinherron.mtconnect.core."),
    CORE: (
        DRIVER_PACKAGE,
        SERVER_PACKAGE,
        "com.inductiveautomation.",
        "com.typesafe.config.",
        "java.io.File",
        "java.io.RandomAccessFile",
        "java.nio.file.",
        "java.nio.channels.File",
        "java.nio.channels.AsynchronousFileChannel",
    ),
    GATEWAY: (SERVER_PACKAGE,),
    SERVER: (DRIVER_PACKAGE,),
}

SDK = "com.inductiveautomation.ignition.gateway.opcua."
SDK_PACKAGES = (
    SDK,
    "com.inductiveautomation.opcua.types.",
    "com.inductiveautomation.xopc.",
)
HOOK = DRIVER_PACKAGE + "MtConnectModuleHook"
INTERNAL_SDK = {
    (HOOK, SDK + "OpcUaModule"),
    (HOOK, SDK + "OpcUaModule$ServerRestartListener"),
    (HOOK, SDK + "server.IgnitionOpcUaServer"),
    (HOOK, SDK + "server.AccessControlConfig"),
}

STATE = "com.kevinherron.opcua.mtconnect.ConditionState"
STATE_VALUES = {
    "com.kevinherron.mtconnect.Observation",
    "com.kevinherron.mtconnect.XmlElement",
    "org.eclipse.milo.opcua.stack.core.StatusCodes",
    "org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode",
}


def allowed(artifact, jar, source, target, module):
    if artifact == CLIENT:
        return module in {jar.name, "java.base", "java.net.http", "java.xml"}
    if target.startswith(FORBIDDEN[artifact]):
        return False

    if target.startswith(SDK_PACKAGES) and not target.startswith(SDK + "server.api."):
        return (source, target) in INTERNAL_SDK

    if source.partition("$")[0] == STATE:
        if target.partition("$")[0] == STATE or target in STATE_VALUES:
            return True
        return module == "java.base" and not target.startswith(
            (
                "java.io.",
                "java.net.",
                "java.nio.",
                "java.lang.System",
                "java.lang.Thread",
                "java.util.Timer",
                "java.util.concurrent.",
            )
        )

    return True


def check(artifact):
    jars = list((Path(artifact) / "target").glob("*.jar"))
    if len(jars) != 1:
        raise SystemExit(
            f"Expected one JAR in {artifact}/target. Run mvn clean verify."
        )
    jar = jars[0]

    # Inspect each JAR alone. Keep class edges even when jdeps reports "not found".
    output = subprocess.check_output(
        ["jdeps", "-verbose:class", "-filter:none", jar], text=True
    )
    classes = set()
    for line in output.splitlines():
        if not line.startswith(" ") or " -> " not in line:
            continue
        source, _, target, module = line.split(maxsplit=3)
        classes.add(source)
        if not allowed(artifact, jar, source, target, module):
            yield f"{source} -> {target}"

        if artifact == CORE and target == "java.lang.System":
            # Include the constant pool to catch method references to System::getenv.
            code = subprocess.check_output(
                ["javap", "-classpath", jar, "-c", "-p", "-v", source], text=True
            )
            if "java/lang/System.getenv:" in code:
                yield f"{source} -> java.lang.System.getenv"

    if not classes:
        yield f"No class dependencies found in {jar}"
    elif artifact == BINDING and STATE not in classes:
        yield f"Missing {STATE} in {jar}"


if __name__ == "__main__":
    violations = [error for project in (CLIENT, *FORBIDDEN) for error in check(project)]
    if violations:
        raise SystemExit("Production boundary violations\n" + "\n".join(violations))
