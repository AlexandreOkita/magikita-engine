#!/bin/bash
# Puts the bridge, with its own Java, in a folder: what both apps carry. Called by mac/build.sh and desktop/build.sh.
#   engine.sh <new folder> [JDK 17 of the system it will run on]     needs Docker with the bridge's image, and JAVA_HOME
set -euo pipefail
relay="${PLAY_RELAY_URL:?Set PLAY_RELAY_URL to the address of the relay the app connects to}"
engine="${1:?Give the new folder}" image="${IMAGE:-deckbench-forge-bridge:local}" jdk="${JAVA_HOME:?Set JAVA_HOME to a JDK 17 for this computer}"
target="${2:-$jdk}"
"$jdk/bin/java" -version 2>&1 | grep -q '"17\.' || { echo "JAVA_HOME is not a JDK 17" >&2; exit 1; }
here="$(cd "$(dirname "$0")" && pwd)" work="$(mktemp -d)" box=""
trap 'rm -rf "$work"; [ -z "$box" ] || docker rm "$box" >/dev/null' EXIT
mkdir -p "$engine/lib" "$engine/assets/res/cardsfolder"
echo "$relay" > "$engine/relay.txt"
box="$(docker create "$image")" bridge=/opt/deckbench-bridge
docker cp -q "$box:$bridge/target/dependency/." "$engine/lib"
docker cp -q "$box:$bridge/target/classes" "$work/classes"
docker cp -q "$box:$bridge/data" "$engine/data"
docker cp -q "$box:$bridge/distribution" "$engine/source-info"
rm "$engine/source-info/README.md" # how our own server runs; the app's source has its own (source.sh)
docker cp -q "$box:$bridge/LICENSE" "$engine/LICENSE"
docker cp -q "$box:$bridge/NOTICE.md" "$engine/NOTICE.md"
docker cp -q "$box:/root/.forge/custom" "$engine/custom"
docker cp -q "$box:/opt/forge-source/forge/forge-gui/res" "$work/res"
# Only what a table opens: Forge's adventure, quest, music and skins are most of its size. The cards go as the one archive
# Forge also reads, instead of 34,000 files.
mv "$work/res/cardsfolder" "$work/cards"
grep -vx cardsfolder "$here/assets.txt" | while read -r part; do mkdir -p "$(dirname "$engine/assets/res/$part")"; mv "$work/res/$part" "$engine/assets/res/$part"; done
find "$work/cards" -type f ! -name '*.txt' -delete
"$jdk/bin/jar" --create --no-manifest --file "$engine/assets/res/cardsfolder/cardsfolder.zip" -C "$work/cards" .
"$jdk/bin/jar" --create --file "$engine/lib/deckbench-bridge.jar" -C "$work/classes" .
"$jdk/bin/jlink" --module-path "$target/jmods" --add-modules java.se,jdk.httpserver,jdk.unsupported,jdk.crypto.ec,jdk.charsets,jdk.zipfs,jdk.localedata \
  --strip-java-debug-attributes --no-header-files --no-man-pages --output "$engine/java"
