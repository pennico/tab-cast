#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Build, test and package DEBUG APKs into dist/ (+ .sha256). Debug builds are named *-debug.apk: they are signed with
# a debug key, so they don't install over a release-signed app (tools/release.sh builds the release APKs).
#   tools/build.sh            tablet app: lint + unit/Robolectric tests (+ :shared, :link) -> dist/tab-cast-<v>-debug.apk
#   tools/build.sh --tv       Tab Cast TV (the browser on the TV)                          -> dist/tab-cast-tv-<v>-debug.apk
#   tools/build.sh --pair     both (the tablet and the TV app belong together)
#   tools/build.sh --probe    the mirroring probe (Gradle property -Pprobe)                -> dist/tab-cast-probe-<v>.apk
#   --replay                  also replay jstest/out recordings through the catch code (network)
# Always runs the host tests of the shared C code first (make -C native test).
set -euo pipefail
cd "$(dirname "$0")/.."
. tools/env.sh
mods=()
gprops=()
for a in "$@"; do
    case "$a" in
        --replay) export TABCAST_REPLAY=1 ;;
        --probe) mods+=(probe); gprops+=(-Pprobe) ;;
        --tv) mods+=(tv) ;;
        --pair) mods+=(app tv) ;;
        *) echo "unknown option $a" >&2; exit 2 ;;
    esac
done
[ ${#mods[@]} -gt 0 ] || mods=(app)
make -s -C native test
tasks=()
for m in "${mods[@]}"; do tasks+=(":$m:lintDebug" ":$m:testDebugUnitTest" ":$m:assembleDebug"); done
case " ${mods[*]} " in *" app "*|*" tv "*) tasks+=(":shared:lintDebug" ":shared:testDebugUnitTest" ":link:test") ;; esac
./gradlew --no-daemon -q ${gprops[@]+"${gprops[@]}"} "${tasks[@]}"
mkdir -p dist
for m in "${mods[@]}"; do
    ver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$m/build.gradle.kts")
    case $m in app) f=tab-cast-$ver-debug.apk ;; tv) f=tab-cast-tv-$ver-debug.apk ;; probe) f=tab-cast-probe-$ver.apk ;; esac
    cp "$m/build/outputs/apk/debug/$m-debug.apk" "dist/$f"
    (cd dist && sha256sum "$f" > "$f.sha256")
    echo "built dist/$f ($(du -h "dist/$f" | cut -f1))"
    cat "dist/$f.sha256"
done
