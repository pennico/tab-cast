#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Renders the generated icons from the SVGs here (Mac only: rsvg-convert from Homebrew, iconutil from macOS).
# The outputs are committed, so builds don't need this:
#   mac/Resources/AppIcon.icns   Tab Cast for Mac (Finder, Open With, the friend's Mac)
#   tools/fdroid/icon.png        the update repo's icon (read by Tab Cast TV's and the tablet app's updaters)
# The Android apps draw the same icon as vectors (tv ic_tv.xml + banner.xml, app ic_launcher_fg.xml + icon_bg).
set -euo pipefail
cd "$(dirname "$0")"
root=../..
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
set_dir="$tmp/AppIcon.iconset"
mkdir -p "$set_dir"
for s in 16 32 128 256 512; do
  rsvg-convert -w "$s" -h "$s" tab-cast-icon-mac.svg -o "$set_dir/icon_${s}x${s}.png"
  rsvg-convert -w $((s * 2)) -h $((s * 2)) tab-cast-icon-mac.svg -o "$set_dir/icon_${s}x${s}@2x.png"
done
iconutil -c icns "$set_dir" -o "$root/mac/Resources/AppIcon.icns"
rsvg-convert -w 512 -h 512 tab-cast-icon.svg -o "$root/tools/fdroid/icon.png"
echo "made mac/Resources/AppIcon.icns and tools/fdroid/icon.png"
