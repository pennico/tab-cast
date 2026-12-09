#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Run the browser scripts with the unpacked Chromium libraries (jstest/setup.sh, once).
#   ./run.sh <name> <url> [seconds]   catch.mjs: record a real page (out/<name>.json)
#   ./run.sh --remote-shot            remote-shot.mjs: the TV's web remote in every state; a check, exit 1 on a FAIL line
#   ./run.sh --shot                   shot.mjs: the start page (needs app/build/start-page from StartPageTest)
#   ./run.sh --play <url> [...]       play.mjs
set -euo pipefail
cd "$(dirname "$0")"
L="$PWD/.libs"
[ -d node_modules/playwright ] || { echo "Playwright is not installed here: run jstest/setup.sh first" >&2; exit 2; }
export LD_LIBRARY_PATH="$L/usr/lib/x86_64-linux-gnu:$L/lib/x86_64-linux-gnu" FONTCONFIG_FILE="$L/fonts.conf"
case "${1:-}" in
    --remote-shot) shift; exec node remote-shot.mjs "$@" ;;
    --shot) shift; exec node shot.mjs "$@" ;;
    --play) shift; exec node play.mjs "$@" ;;
    ""|-*) echo "usage: ./run.sh <name> <url> [seconds] | --remote-shot | --shot | --play <url> [...]" >&2; exit 2 ;;
esac
exec node catch.mjs "$@"
