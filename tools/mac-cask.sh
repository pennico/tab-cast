#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Points the Homebrew cask (Casks/tab-cast-mac.rb) at a published Mac release: rewrites its version and sha256 from
# the SHA256SUMS of GitHub release mac-v<version>. Run it after `gh release create mac-v<version>`, then commit and push.
# When mac/build/dist/SHA256SUMS (from `make -C mac dist`) is there too, both must give the same hash: a zip made again
# after the upload has another hash, and a cask with it would fail every install. Changes nothing on any error.
# usage: tools/mac-cask.sh <version>     e.g. tools/mac-cask.sh 0.7.2
#        MAC_CASK_SUMS=<file>            use this SHA256SUMS in place of mac/build/dist/SHA256SUMS
#        MAC_CASK_OFFLINE=1              don't download the release's SHA256SUMS (then MAC_CASK_SUMS or the local one is used)
set -euo pipefail
sums=${MAC_CASK_SUMS:-}
if [ -n "$sums" ] && [ "${sums#/}" = "$sums" ]; then sums="$PWD/$sums"; fi   # relative to where it was run
cd "$(dirname "$0")/.."
die() { echo "mac-cask: $*" >&2; exit 1; }

[ $# -eq 1 ] || die "usage: tools/mac-cask.sh <version>"
ver=$1
[[ $ver =~ ^[0-9]+(\.[0-9]+)+$ ]] || die "'$ver' is not a version like 0.7.2"
cask=Casks/tab-cast-mac.rb
zip="tab-cast-mac-$ver.zip"
sums=${sums:-mac/build/dist/SHA256SUMS}
[ -f "$cask" ] || die "$cask is missing"

# The hash for $zip in a SHA256SUMS text on stdin; shasum -a 256 writes "<hex>  <name>" or "<hex> *<name>".
hash_of() {
  awk -v z="$zip" '($2 == z || $2 == "*" z) && $1 ~ /^[0-9a-fA-F]+$/ && length($1) == 64 { print tolower($1) }'
}
one() {  # $1 = the hashes found, $2 = where from
  [ -n "$1" ] || die "$2 has no SHA-256 line for $zip"
  [ "$(printf '%s\n' "$1" | wc -l)" -eq 1 ] || die "$2 has more than one line for $zip"
}

sha='' released='' local_=''
if [ "${MAC_CASK_OFFLINE:-}" != 1 ]; then
  url="https://github.com/pennico/tab-cast/releases/download/mac-v$ver/SHA256SUMS"
  text=$(curl -fsSL --proto =https --max-time 60 "$url") || die "can't download $url (is release mac-v$ver published? MAC_CASK_OFFLINE=1 skips this)"
  released=$(printf '%s\n' "$text" | hash_of); one "$released" "the release's SHA256SUMS"
  sha=$released
fi
if [ -f "$sums" ]; then
  local_=$(hash_of < "$sums"); one "$local_" "$sums"
  if [ -n "$released" ] && [ "$local_" != "$released" ]; then
    die "$sums ($local_) differs from the release ($released): the cask must have the release's hash"
  fi
  sha=${sha:-$local_}
fi
[ -n "$sha" ] || die "$sums is missing (offline): run 'make -C mac dist' for $ver, or drop MAC_CASK_OFFLINE"

for key in version sha256; do
  n=$(grep -cE "^  $key \"[^\"]*\"$" "$cask" || true)
  [ "$n" -eq 1 ] || die "$cask must have exactly one '  $key \"…\"' line (found $n)"
done

tmp=$(mktemp "$cask.XXXXXX")
trap 'rm -f "$tmp"' EXIT
sed -E -e "s/^  version \"[^\"]*\"$/  version \"$ver\"/" -e "s/^  sha256 \"[^\"]*\"$/  sha256 \"$sha\"/" "$cask" > "$tmp"
if ! grep -qxF "  version \"$ver\"" "$tmp" || ! grep -qxF "  sha256 \"$sha\"" "$tmp"; then
  die "the rewrite of $cask failed"
fi
cat "$tmp" > "$cask"
echo "$cask: version $ver, sha256 $sha"
