#!/usr/bin/env bash
# Rebuild the checked-in OPC UA model, or verify it without writing to the source tree.
set -euo pipefail
cd "$(dirname "$0")/.."

if (( $# > 1 )) || [[ -n ${1:-} && $1 != --check ]]; then
  echo "Usage: $0 [--check]" >&2
  exit 2
fi

revision=c90e0417976cdfdde23d45fc7e6e5fb2f5769b50
repo=${CODEGEN_REPO:-../opc-ua-codegen2}
if ! git -C "$repo" cat-file -e "$revision^{commit}"; then
  echo "Expected opc-ua-codegen2 with commit $revision at $repo. See docs/maintenance.md." >&2
  exit 1
fi
command -v rsync >/dev/null || { echo "Install rsync to synchronize generated sources." >&2; exit 1; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Build only the generator at the pinned commit. Ignore edits in its working tree.
git -C "$repo" archive "$revision" pom.xml uanodeset-codegen/src/main uanodeset-codegen/pom.xml |
  tar -xC "$work"
cp codegen/Generate.java "$work/uanodeset-codegen/src/main/java/"

module=mtconnect-opc-ua
nodeset=$PWD/$module/src/main/resources/Opc.Ua.MTConnect.NodeSet2.xml
package=com/kevinherron/opcua/mtconnect
source=$module/src/main/java/$package
staging=$work/staging/$module
output=$staging/src/main/java
mkdir -p "$output"

# Format the staged output in isolation using the same Spotless configuration as the binding.
cp pom.xml "$work/staging/"
cp "$module/pom.xml" "$staging/"
mvn -q -ntp -f "$work/uanodeset-codegen/pom.xml" -Dmilo.version=1.1.8 compile \
  org.codehaus.mojo:exec-maven-plugin:3.5.0:java -Dexec.mainClass=Generate \
  "-Dexec.args=\"$nodeset\" \"$output\""
mvn -q -ntp -f "$staging/pom.xml" spotless:apply

for generated in MtConnectNodeIds model/DataTypeInitializer \
    model/server/ObjectTypeInitializer model/server/VariableTypeInitializer; do
  test -s "$output/$package/$generated.java" || {
    echo "Generation failed to produce $generated.java" >&2
    exit 1
  }
done

# Retire obsolete generated files only. Protect all handwritten classes in this package.
sync=(rsync --recursive --checksum --delete-after --itemize-changes
  --include='/MtConnectNodeIds*.java' --include='/model/' --include='/model/**/'
  --include='/model/**.java' --exclude='*')

if [[ ${1:-} == --check ]]; then
  changes=$("${sync[@]}" --dry-run "$output/$package/" "$source/")
  if [[ -n $changes ]]; then
    printf 'Generated sources differ:\n%s\n' "$changes" >&2
    exit 1
  fi
  echo "Generated sources match the checked-in model."
else
  "${sync[@]}" "$output/$package/" "$source/"
fi
