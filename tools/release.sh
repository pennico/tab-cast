#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds the release APKs of both apps (Tab Cast and Tab Cast TV share the release key) from a tagged commit:
#   1. refuses a tree with changes or untracked files (not ignored), or a HEAD that is not the tag v<versionName>
#      (both apps carry the same versionName)
#   2. tools/build.sh --pair: native host tests, lint, unit and Robolectric tests, the debug APKs
#   3. :app:assembleRelease :tv:assembleRelease, signed with the release key from $TABCAST_KEYDIR (decoded into a
#      private temp folder that is removed on exit, as tools/publish-fdroid.sh does)
#   4. tools/check-release-apk.sh on both (versions, release certificate, filter lists, native library, bundled
#      archives the same as in the debug build)
#   5. copies them to dist/release/tab-cast-<v>.apk and dist/release/tab-cast-tv-<v>.apk, writes
#      dist/release/SHA256SUMS, and runs scripts/scan-apk.sh on both
# These are the files for a GitHub release and for the tablet (adb install -r dist/release/tab-cast-<v>.apk). The
# tablet never gets a debug build: it is release-signed, and a debug APK (dist/*-debug.apk) doesn't install over it.
#
#   tools/release.sh              the release (needs the tag)
#   tools/release.sh --untagged   a trial run of the same steps on the working tree as it is: writes to
#                                 dist/release-untagged/ instead, never to dist/release/. Not for publishing.
#
# Keys (never in git), rendered into $TABCAST_KEYDIR: tab-cast-release.p12.b64 (PKCS12, alias tab-cast) and release.env
# (a line TABCAST_RELEASE_STORE_PASSWORD=…). tools/env.sh may set TABCAST_KEYDIR from a git-ignored private/env.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
UNTAGGED=0
for a in "$@"; do case "$a" in --untagged) UNTAGGED=1 ;; *) echo "unknown option $a" >&2; exit 2 ;; esac; done
. tools/env.sh

ver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
tvver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' tv/build.gradle.kts)
if [ -z "$ver" ] || [ "$ver" != "$tvver" ]; then echo "app ($ver) and tv ($tvver) versionName differ" >&2; exit 1; fi
clean=1
git diff --quiet HEAD -- || clean=0
[ -z "$(git ls-files --others --exclude-standard)" ] || clean=0
tagged=0
git tag --points-at HEAD | grep -qx "v$ver" && tagged=1
if [ $UNTAGGED = 1 ]; then
    OUT=dist/release-untagged
    echo "WARNING: trial run (--untagged): tree clean=$clean, HEAD tagged v$ver=$tagged. Output in $OUT/ is NOT a release." >&2
else
    OUT=dist/release
    [ $clean = 1 ] || { echo "the tree has changes or untracked files: commit or stash them first (git status)" >&2; exit 1; }
    [ $tagged = 1 ] || { echo "HEAD is not the tag v$ver: tag the release commit first (git tag -a v$ver)" >&2; exit 1; }
fi

KEYDIR=${TABCAST_KEYDIR:?set TABCAST_KEYDIR to the folder with the release key files (see the top of this script)}
for f in tab-cast-release.p12.b64 release.env; do
    [ -s "$KEYDIR/$f" ] || { echo "missing $KEYDIR/$f (release keys not rendered yet?)" >&2; exit 1; }
done
tmp=$(mktemp -d); chmod 700 "$tmp"
trap 'rm -rf "$tmp"' EXIT
base64 -d "$KEYDIR/tab-cast-release.p12.b64" > "$tmp/app.p12"
# release.env: NAME=value lines, read without sourcing (no shell evaluation of the values).
val() { sed -n "s/^$1=//p" "$KEYDIR/release.env" | head -n1; }
TABCAST_RELEASE_STORE_PASSWORD=$(val TABCAST_RELEASE_STORE_PASSWORD)
[ -n "$TABCAST_RELEASE_STORE_PASSWORD" ] || { echo "release.env lacks the TABCAST_RELEASE_STORE_PASSWORD line" >&2; exit 1; }
export TABCAST_RELEASE_STORE="$tmp/app.p12" TABCAST_RELEASE_STORE_PASSWORD TABCAST_RELEASE_KEY_ALIAS=tab-cast

echo "== tests + debug pair (tools/build.sh --pair) =="
tools/build.sh --pair
echo "== release build of both apps ($ver) =="
./gradlew --no-daemon -q :app:assembleRelease :tv:assembleRelease
rm -rf "$OUT"; mkdir -p "$OUT"
for m in app tv; do
    case $m in app) f=tab-cast-$ver.apk ;; tv) f=tab-cast-tv-$ver.apk ;; esac
    src="$m/build/outputs/apk/release/$m-release.apk"
    [ -f "$src" ] || { echo "no signed $src (unsigned build?)" >&2; exit 1; }
    tools/check-release-apk.sh "$m" "$src" "$m/build/outputs/apk/debug/$m-debug.apk"
    cp "$src" "$OUT/$f"
done
(cd "$OUT" && sha256sum tab-cast-*.apk > SHA256SUMS)
echo "== private patterns in the APKs =="
scripts/scan-apk.sh "$OUT"/tab-cast-*.apk
echo
cat "$OUT/SHA256SUMS"
if [ $UNTAGGED = 1 ]; then echo "trial run done: $OUT/ (not a release)"; else echo "release $ver ready in $OUT/"; fi
