#!/bin/bash
# Packs the panel and the bridge, with its own Java, into Magikita.app: whoever hosts installs nothing else. Apple Silicon.
# Needs Docker with the bridge's image, Xcode and a JDK 17 for this Mac (JAVA_HOME).
#   services/play-relay/mac/build.sh <folder for Magikita.app> [version]
# To give it to anyone, two things of an Apple Developer account, kept in this Mac's keychain (see the README): SIGN_AS, the name
# of a "Developer ID Application" certificate, and NOTARY, the name of the saved notarytool credentials. Both make a .dmg too.
set -euo pipefail
out="${1:?Give the folder for Magikita.app}/Magikita.app" version="${2:-0.1.0}"
[ -e "$out" ] && { echo "$out already exists" >&2; exit 1; }
here="$(cd "$(dirname "$0")" && pwd)" work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
swift build --package-path "$here" -c release
app="$work/Magikita.app/Contents" engine="$work/Magikita.app/Contents/Resources/engine"
mkdir -p "$app/MacOS" "$app/Resources"
cp "$here/.build/release/Magikita" "$app/MacOS/"
swift "$here/icon.swift" "$here/../../../app/icon.svg" "$work/icon.iconset"
iconutil -c icns "$work/icon.iconset" -o "$app/Resources/Magikita.icns"

"$here/../engine.sh" "$engine"

cat > "$app/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>br.com.magikita.host</string>
<key>CFBundleName</key><string>Magikita</string>
<key>CFBundleExecutable</key><string>Magikita</string>
<key>CFBundleIconFile</key><string>Magikita</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>$version</string>
<key>CFBundleVersion</key><string>$version</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>LSApplicationCategoryType</key><string>public.app-category.card-games</string>
<key>CFBundleDevelopmentRegion</key><string>en</string>
<key>CFBundleLocalizations</key><array><string>en</string><string>pt-BR</string></array>
<key>NSHighResolutionCapable</key><true/>
</dict></plist>
PLIST
"$here/sign.sh" "$work/Magikita.app"
mkdir -p "$(dirname "$out")"; mv "$work/Magikita.app" "$out"
du -sh "$out"
[ -n "${SIGN_AS:-}" ] && [ -n "${NOTARY:-}" ] || { echo "Signed for this Mac only: SIGN_AS and NOTARY make one to give away."; exit 0; }

dmg="$(dirname "$out")/Magikita-$version.dmg"
mkdir "$work/disk"; ditto "$out" "$work/disk/Magikita.app"; ln -s /Applications "$work/disk/Applications"
hdiutil create -quiet -fs HFS+ -volname Magikita -srcfolder "$work/disk" -format ULMO "$dmg"
codesign --timestamp --sign "$SIGN_AS" "$dmg"
# Apple answers in a few minutes; when it refuses: xcrun notarytool log <id> --keychain-profile "$NOTARY"
xcrun notarytool submit "$dmg" --keychain-profile "$NOTARY" --wait | tee "$work/answer"
grep -q 'status: Accepted' "$work/answer" || exit 1
xcrun stapler staple "$dmg"
spctl --assess --type open --context context:primary-signature --verbose "$dmg"
du -sh "$dmg"
