#!/bin/bash
# Packs Magikita.app in a disk image whose window shows to drag it to Applications. Called by build.sh.
#   disk.sh <Magikita.app> <file.dmg> <version>     Finder arranges the window: macOS asks once to let the terminal control it
set -euo pipefail
app="${1:?Give the app}" dmg="${2:?Give the .dmg}" name="Magikita ${3:?Give the version}"
# A game played from this copy of the app leaves a log inside it, and macOS would refuse the app.
codesign --verify --deep --strict "$app"
[ -e "$dmg" ] && { echo "$dmg already exists" >&2; exit 1; }
# Finder finds the disk by its name.
[ -e "/Volumes/$name" ] && { echo "Eject the disk \"$name\" first" >&2; exit 1; }
here="$(cd "$(dirname "$0")" && pwd)" work="$(mktemp -d)" device=
trap '[ -z "$device" ] || hdiutil detach -quiet -force "$device" || true; rm -rf "$work"' EXIT
mkdir -p "$work/disk/.background"
swift "$here/disk.swift" "$work/disk/.background/window.tiff"
ditto "$app" "$work/disk/Magikita.app"; ln -s /Applications "$work/disk/Applications"
hdiutil create -quiet -fs HFS+ -volname "$name" -srcfolder "$work/disk" -format UDRW "$work/disk.dmg"
device="$(hdiutil attach -readwrite -noverify -noautoopen "$work/disk.dmg" | awk '/^\/dev\// { print $1; exit }')"
# The window's 28 more points are its title bar.
osascript - "$name" <<'SCRIPT'
on run {diskName}
  with timeout of 40 seconds
    tell application "Finder" to tell disk diskName
      open
      tell container window
        set current view to icon view
        set toolbar visible to false
        set statusbar visible to false
        set bounds to {200, 160, 840, 588}
      end tell
      tell icon view options of container window
        set arrangement to not arranged
        set icon size to 112
        set text size to 13
      end tell
      set background picture of icon view options of container window to file ".background:window.tiff"
      set position of item "Magikita.app" to {170, 220}
      set position of item "Applications" to {470, 220}
      update without registering applications
      delay 2
      close
    end tell
  end timeout
end run
SCRIPT
for _ in $(seq 20); do [ -s "/Volumes/$name/.DS_Store" ] && break; sleep 0.5; done
[ -s "/Volumes/$name/.DS_Store" ] || { echo "Finder did not save the window" >&2; exit 1; }
rm -rf "/Volumes/$name/.fseventsd"; sync
hdiutil detach -quiet "$device"; device=
hdiutil convert -quiet "$work/disk.dmg" -format ULMO -o "$dmg"
