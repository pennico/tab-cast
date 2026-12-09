#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Checks a release APK before it goes out (tools/release.sh runs it on both apps):
#   - package name, versionCode and versionName as in <module>/build.gradle.kts (aapt2 dump badging), not debuggable
#   - signed (apksigner verify) with the release key: certificate SHA-256 = RELEASE_CERT below
#   - every filter list that shared/src/main/assets/filters/lists.txt ships (not marked "download") is in
#     assets/filters/<name>.txt and not empty, and lists.txt itself is there
#   - tablet app: lib/<abi>/libtcmirror.so for every ABI it ships
#   - THIRD_PARTY.md names every native library, every part of the bundled Python archive and every Rust crate the
#     FCast SDK's library carries (tools/check-third-party.py)
#   - with a debug APK given: the bundled archives lib/<abi>/*.zip.so (yt-dlp's Python) are byte for byte the same in
#     both builds (the release packaging must not change them)
# Needs aapt2 and apksigner on the PATH (tools/env.sh).
#   tools/check-release-apk.sh <app|tv> <release apk> [debug apk]
set -euo pipefail
cd "$(dirname "$0")/.."
RELEASE_CERT=4ea83c17dc2043038ead0b9750b06ca9691185588ee93d89b6dcbe95f1076d37   # the release key (alias tab-cast)
m=${1:?usage: tools/check-release-apk.sh <app|tv> <release apk> [debug apk]}
apk=${2:?usage: tools/check-release-apk.sh <app|tv> <release apk> [debug apk]}
dbg=${3:-}
case $m in app) id=dk.pennico.tabcast ;; tv) id=dk.pennico.tabcast.tv ;; *) echo "module must be app or tv" >&2; exit 2 ;; esac
[ -f "$apk" ] || { echo "no such file: $apk" >&2; exit 1; }
for t in aapt2 apksigner python3; do command -v $t >/dev/null || { echo "check-release-apk: $t not on the PATH (. tools/env.sh)" >&2; exit 1; }; done
bad=0
no() { echo "  FAIL: $*" >&2; bad=1; }

ver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$m/build.gradle.kts")
code=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$m/build.gradle.kts")
badging=$(aapt2 dump badging "$apk")
pkgline=$(echo "$badging" | sed -n '1{/^package:/p}')
[[ $pkgline == *"name='$id'"* ]] || no "package name is not $id"
[[ $pkgline == *"versionCode='$code'"* ]] || no "versionCode is not $code"
[[ $pkgline == *"versionName='$ver'"* ]] || no "versionName is not $ver"
! echo "$badging" | grep -qx 'application-debuggable' || no "the APK is debuggable"

apksigner verify "$apk" >/dev/null 2>&1 || no "apksigner verify failed"
cert=$(apksigner verify --print-certs "$apk" 2>/dev/null | sed -n 's/.*SHA-256 digest: //p' | sort -u)
[ "$cert" = "$RELEASE_CERT" ] || no "not signed with the release key alone (certificate SHA-256 ${cert:0:8}…)"

entries=$(python3 -I -c 'import sys, zipfile; print("\n".join(i.filename + "\t" + str(i.file_size) for i in zipfile.ZipFile(sys.argv[1]).infolist()))' "$apk")
has() { echo "$entries" | awk -F'\t' -v e="$1" '$1 == e && $2 > 0 { f = 1 } END { exit !f }'; }
has assets/filters/lists.txt || no "assets/filters/lists.txt missing"
while IFS='|' read -r name _url _lic dl; do
    case $name in ''|'#'*) continue ;; esac
    if [ "${dl:-}" = download ]; then
        ! has "assets/filters/$name.txt" || no "assets/filters/$name.txt is shipped but lists.txt says download-only"
    else
        has "assets/filters/$name.txt" || no "assets/filters/$name.txt missing or empty"
    fi
done < shared/src/main/assets/filters/lists.txt

if [ "$m" = app ]; then
    abis=$(echo "$entries" | sed -n 's|^lib/\([^/]*\)/.*|\1|p' | sort -u)
    [ -n "$abis" ] || no "no native libraries at all"
    for a in $abis; do has "lib/$a/libtcmirror.so" || no "lib/$a/libtcmirror.so missing"; done
fi

python3 -I tools/check-third-party.py "$apk" || no "THIRD_PARTY.md does not name everything the APK ships"

if [ -n "$dbg" ]; then
    # shellcheck disable=SC2016
    diff_out=$(python3 -I -c '
import sys, zipfile, hashlib
def zs(p):
    z = zipfile.ZipFile(p)
    return {n: hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if n.startswith("lib/") and n.endswith(".zip.so")}
r, d = zs(sys.argv[1]), zs(sys.argv[2])
for n in sorted(set(r) | set(d)):
    if r.get(n) != d.get(n): print(n)
' "$apk" "$dbg")
    [ -z "$diff_out" ] || no "bundled archives differ from the debug build: $(echo "$diff_out" | paste -sd' ' -)"
fi

if [ $bad = 0 ]; then echo "release APK ok: ${apk##*/} ($id $ver, code $code, release key)"; else echo "release APK check failed: $apk" >&2; exit 1; fi
