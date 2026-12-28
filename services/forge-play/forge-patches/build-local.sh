#!/bin/sh
# Build the patched Forge jars for local development or apply the same patches in Docker.
#   sh services/forge-play/forge-patches/build-local.sh [OUT_DIR]
# OUT_DIR default: $FORGE_PATCHED_JARS, else ~/.deckbench/forge-patched/<FORGE_TAG>.
# Steps, the same as the Dockerfile's forge-build stage: a clean sparse clone of upstream Forge at the tag and revision
# pinned in ../Dockerfile, `git apply --check` + `git apply` of every forge-patches/*.patch (stops naming the first one
# that does not apply), the purity guard (check-cardproperty.sh), then `mvn package` of the modules the patches touch.
# OUT_DIR receives the forge-core, forge-game and forge-ai jars and PATCHES.sha256.
# Maven keeps the stock jars in ~/.m2.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
# Called from the pinned Forge checkout in both Docker and local builds.
apply_patches() {
  for p in "$HERE"/*.patch; do
    [ -e "$p" ] || continue
    git apply --check "$p" || { echo "FORGE PATCH DOES NOT APPLY to $1: $(basename "$p")"; exit 1; }
    git apply "$p"
    echo "applied $(basename "$p")"
  done
  if [ -e "$HERE/0002-cardproperty-fallthrough-memo.patch" ]; then
    sh "$HERE/check-cardproperty.sh" .
  fi
}
if [ "${1:-}" = --apply-only ]; then
  apply_patches "$2"
  exit 0
fi

DOCKERFILE="$HERE/../Dockerfile"
TAG=$(sed -n 's/^ARG FORGE_TAG=//p' "$DOCKERFILE" | head -1)
REV=$(sed -n 's/^ARG FORGE_REVISION=//p' "$DOCKERFILE" | head -1)
[ -n "$TAG" ] && [ -n "$REV" ] || { echo "cannot read FORGE_TAG / FORGE_REVISION from $DOCKERFILE"; exit 1; }
VER=${TAG#forge-}
OUT=${1:-${FORGE_PATCHED_JARS:-$HOME/.deckbench/forge-patched/$TAG}}
SUM=$(cat "$HERE"/*.patch | sha256sum | cut -d' ' -f1)

if [ -f "$OUT/PATCHES.sha256" ] && [ "$(cat "$OUT/PATCHES.sha256")" = "$SUM" ] && [ -f "$OUT/forge-core-$VER.jar" ] && [ -f "$OUT/forge-game-$VER.jar" ] && [ -f "$OUT/forge-ai-$VER.jar" ]; then
  echo "patched Forge jars up to date in $OUT"; exit 0
fi
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
# A user-supplied output directory can contain an unrelated src/ tree.
SRC=$(mktemp -d "$OUT/build.XXXXXXXX") || exit 1
trap 'cd "$OUT" && rm -rf -- "$SRC"' EXIT
echo "cloning Forge $TAG (sparse: root pom, .mvn, forge-core, forge-game, forge-ai) into $SRC"
git -c core.autocrlf=false -c advice.detachedHead=false clone -q --depth 1 --branch "$TAG" --filter=blob:none --sparse https://github.com/Card-Forge/forge.git "$SRC"
cd "$SRC"
git sparse-checkout set forge-core forge-game forge-ai .mvn
test "$(git rev-parse HEAD)" = "$REV" || { echo "Forge $TAG is not at the pinned revision $REV"; exit 1; }

apply_patches "$TAG"

# Keep all three modules in the same Maven reactor. Patch 0007 calls patched
# forge-core from forge-game. The upstream reactor also lists modules
# outside this sparse checkout, so supply a local three-module aggregator.
cat > patch-build.xml <<'EOF'
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>deckbench</groupId>
  <artifactId>forge-patch-build</artifactId>
  <version>1</version>
  <packaging>pom</packaging>
  <modules>
    <module>forge-core</module>
    <module>forge-game</module>
    <module>forge-ai</module>
  </modules>
</project>
EOF
mvn -B -q -o -f patch-build.xml -DskipTests -s .mvn/local-settings.xml package ||
  mvn -B -q -f patch-build.xml -DskipTests -s .mvn/local-settings.xml package
for m in forge-core forge-game forge-ai; do
  cp "$m/target/$m-$VER.jar" "$OUT/$m-$VER.jar"
done
echo "$SUM" > "$OUT/PATCHES.sha256"
echo "patched Forge jars ready in $OUT:"; ls -l "$OUT"/*.jar
