#!/bin/bash
# Signs Magikita.app with the hardened runtime, inside out: what Apple's notarization asks. Called by build.sh.
#   sign.sh <Magikita.app>     SIGN_AS: a Developer ID Application identity; without it the signature is only good on this Mac
set -euo pipefail
app="${1:?Give the app}" as="${SIGN_AS:--}" work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
engine="$app/Contents/Resources/engine"
# Java writes the code it runs as it goes. Libraries must be Apple's or of the same team, which a signature of this Mac has not.
/usr/libexec/PlistBuddy -c 'Add :com.apple.security.cs.allow-jit bool true' "$work/java.plist" >/dev/null
if [ "$as" = - ]; then stamp=--timestamp=none; /usr/libexec/PlistBuddy -c 'Add :com.apple.security.cs.disable-library-validation bool true' "$work/java.plist"; else stamp=--timestamp; fi
sign() { codesign --force --options runtime "$stamp" --sign "$as" "$@" 2>&1 | grep -v 'replacing existing signature' || true; }

# Apple also looks inside the archives.
for jar in "$engine"/lib/*.jar; do
  libraries="$(unzip -Z1 "$jar" | grep -E '\.(dylib|jnilib)$' || true)"
  [ -n "$libraries" ] || continue
  rm -rf "$work/jar"; mkdir "$work/jar"
  while read -r library; do unzip -q "$jar" "$library" -d "$work/jar"; sign "$work/jar/$library"; done <<< "$libraries"
  (cd "$work/jar" && zip -q -X "$jar" -r .)
done
find "$engine/java" -type f \( -name '*.dylib' -o -perm +111 \) | while read -r file; do
  file -b "$file" | grep -q 'Mach-O' || continue
  case "$file" in *.dylib) sign "$file" ;; *) sign --entitlements "$work/java.plist" "$file" ;; esac
done
sign "$app"
codesign --verify --deep --strict "$app"
