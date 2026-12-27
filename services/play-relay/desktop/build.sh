#!/bin/bash
# Packs the Windows app from a Mac or Linux, as a folder and a .zip of it. Needs Docker with the bridge's image, the .NET SDK
# (DOTNET, or on the PATH), JAVA_HOME at a JDK 17 for this computer and WINDOWS_JDK at the same JDK for Windows, unzipped.
#   services/play-relay/desktop/build.sh <folder for Magikita> [version]
set -euo pipefail
out="${1:?Give the folder for Magikita}" version="${2:-0.1.0}"
[ -e "$out/Magikita" ] || [ -e "$out/Magikita-$version-windows.zip" ] && { echo "$out already has a package" >&2; exit 1; }
[ -d "${WINDOWS_JDK:?Set WINDOWS_JDK to a JDK 17 for Windows}/jmods" ] || { echo "WINDOWS_JDK has no jmods" >&2; exit 1; }
here="$(cd "$(dirname "$0")" && pwd)" work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/source" "$work/Magikita"; cp "$here"/*.cs "$here"/Magikita.* "$here/app.manifest" "$work/source/"
"${DOTNET:-dotnet}" build "$work/source" -c Release -v q -nologo -p:Version="$version" -o "$work/panel"
cp "$work/panel/Magikita.exe" "$work/Magikita/"
"$here/../engine.sh" "$work/Magikita/engine" "$WINDOWS_JDK"
(cd "$work" && zip -q -r -X Magikita.zip Magikita)
mkdir -p "$out"; mv "$work/Magikita.zip" "$out/Magikita-$version-windows.zip"; mv "$work/Magikita" "$out/Magikita"
du -sh "$out/Magikita" "$out/Magikita-$version-windows.zip"
