#!/bin/bash
# Packs the source of a packed app, which the GPL asks to go next to its download. The engine's comes from the image the app was made
# of, not from this checkout, which may have moved on; the panels' comes from this checkout: run it right after packing them.
#   source.sh <the app's engine folder, or - for the image alone> <folder for the .tar.gz> [version]     needs Docker with the bridge's image, and the internet
set -euo pipefail
engine="${1:?Give the engine folder of the packed app}" out="${2:?Give the folder for the source}" version="${3:-0.1.0}"
image="${IMAGE:-deckbench-forge-bridge:local}" name="Magikita-$version-source"
[ -e "$out/$name.tar.gz" ] && { echo "$out/$name.tar.gz already exists" >&2; exit 1; }
here="$(cd "$(dirname "$0")" && pwd)" work="$(mktemp -d)" box=""
trap 'rm -rf "$work"; [ -z "$box" ] || docker rm "$box" >/dev/null' EXIT

# An app of another image would get a source that is not its own.
box="$(docker create "$image")" bridge=/opt/deckbench-bridge
docker cp -q "$box:$bridge/target/classes" "$work/classes"
docker cp -q "$box:$bridge/target/dependency" "$work/lib"
if [ "$engine" != - ]; then
  mkdir "$work/packed"; unzip -q "$engine/lib/deckbench-bridge.jar" -d "$work/packed"
  diff -rq -x META-INF "$work/classes" "$work/packed" >&2 || { echo "The app was not made of the image $image" >&2; exit 1; }
  for jar in "$work"/lib/forge-*.jar; do cmp "$jar" "$engine/lib/$(basename "$jar")" >&2 || exit 1; done
fi

# The panels, only what git knows, and in the repository's own folders, so that the scripts work.
mkdir -p "$work/extra/services/play-relay" "$work/extra/services/forge-play" "$work/extra/app"
(cd "$here" && git ls-files -z --cached --others --exclude-standard mac desktop engine.sh source.sh source-readme.md assets.txt \
  | xargs -0 tar -cf - ) | tar -xf - -C "$work/extra/services/play-relay"
cp "$here/../../app/icon.svg" "$work/extra/app/"
libraries="$(cd "$work/lib" && ls | grep -v '^forge-' | sed 's/^/- /')"
sed "s/@VERSION@/$version/g" "$here/source-readme.md" > "$work/extra/README.md"
printf '%s\n' "$libraries" >> "$work/extra/README.md"
# The libraries' own sources, at the versions the bridge uses, from Maven Central. Some have none there: source-readme.md says which.
mkdir "$work/extra/libraries"
docker run --rm --entrypoint bash "$image" -c '
  mvn -B -q -f /opt/deckbench-bridge/pom.xml dependency:copy-dependencies -DincludeScope=runtime -DexcludeGroupIds=forge \
    -Dclassifier=sources -DfailOnMissingClassifierArtifact=false -DoutputDirectory=/tmp/libraries >&2
  tar -cf - -C /tmp/libraries .' | tar -xf - -C "$work/extra/libraries"
ls "$work/extra/libraries"/netty-common-*-sources.jar >/dev/null
# Its jar of sources leaves out the part in C, which the app carries compiled.
lz4="$(ls "$work/lib" | sed -n 's/^lz4-java-\(.*\)\.jar$/\1/p')"
git -c advice.detachedHead=false -c core.autocrlf=false clone -q --depth 1 --branch "v$lz4" --recurse-submodules --shallow-submodules https://github.com/yawkat/lz4-java "$work/lz4"
mkdir "$work/extra/libraries/lz4-java-$lz4"
tar -cf - --exclude '.git*' -C "$work/lz4" . | tar -xf - -C "$work/extra/libraries/lz4-java-$lz4"
ls "$work/extra/libraries/lz4-java-$lz4/src/lz4/lib/lz4.c" >/dev/null
echo "How to build it: README.md, at the root of this package." > "$work/extra/services/forge-play/README.md"

mkdir -p "$out"
# Written inside Linux: Forge has file names that a Mac's disk would change.
COPYFILE_DISABLE=1 tar --no-xattrs -cf - -C "$work/extra" . | docker run --rm -i --network none --entrypoint bash "$image" -c '
  set -euo pipefail
  root="/tmp/$1"; mkdir -p "$root/forge"; tar -xf - --no-same-owner -C "$root"
  cd /opt/forge-source/forge
  # --others: the patches also add files to Forge, which its git does not know.
  { git ls-files -z --cached --others --exclude-standard -- ":(glob)*" .mvn forge-core forge-game forge-ai forge-gui ":!forge-gui/res" ":!:(glob)**/.flattened-pom.xml"
    while read -r part; do git ls-files -z -- "forge-gui/res/$part"; done < <(tr -d "\r" < "$root/services/play-relay/assets.txt") # a Windows checkout ends its lines with CR
  } | tar --null -T - -cf - | tar -xf - -C "$root/forge"
  play="$root/services/forge-play"; mkdir -p "$play/bridge"
  cd /opt/deckbench-bridge
  cp -r pom.xml src data "$play/bridge/"
  cp LICENSE NOTICE.md "$play/"; cp LICENSE NOTICE.md "$root/"
  cp -r distribution/Dockerfile distribution/compose.yaml distribution/smoke.mjs distribution/forge-patches "$play/"
  cp -r /root/.forge/custom "$play/custom"
  tar -C /tmp --sort=name --owner=0 --group=0 --numeric-owner -czf - "$1"' source "$name" > "$work/$name.tar.gz"
gzip -t "$work/$name.tar.gz"
mv "$work/$name.tar.gz" "$out/"
du -sh "$out/$name.tar.gz"
[ "$engine" = - ] || echo "Publish next to it the source of its Java, Temurin $(sed -n 's/^JAVA_VERSION="\(.*\)"/\1/p' "$engine/java/release"): the \"sources\" file at adoptium.net"
