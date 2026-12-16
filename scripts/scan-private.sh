#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Fails if a file contains a private pattern: local-network addresses, key-shaped strings, keystores, home folders,
# or anything in PRIVATE_PATTERNS (CI: a repository variable; locally: one regex per line in private/patterns.txt,
# which git ignores). Prints file:line only, never the matching text.
# The third-party filter lists (shared/src/main/assets/filters/<list>.txt, downloaded verbatim by
# tools/fetch-filters.sh) are skipped: they are full of addresses and short ids.
# Binary files (APKs, jars, images) are skipped: scripts/scan-apk.sh turns a built APK's strings into text files and
# runs this over them.
# usage: scripts/scan-private.sh          the tracked and untracked (not ignored) files of this checkout
#        scripts/scan-private.sh <dir>    every text file under <dir>, e.g. an unpacked `git archive`
#        scripts/scan-private.sh --stdin  the text on standard input (e.g. a commit message and author); says only
#                                         whether it matched
# Exit 0: clean; 1: a match (or the scan could not run).
set -euo pipefail
cd "$(dirname "$0")/.."
PATTERNS='192\.168\.[0-9]|(^|[^0-9.])10\.[0-9]+\.[0-9]+\.[0-9]+([^0-9.]|$)|172\.(1[6-9]|2[0-9]|3[01])\.[0-9]+\.[0-9]+|100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]+\.[0-9]+|AIza[A-Za-z0-9_-]{10}|gh[pousr]_[A-Za-z0-9]{20}|sk-[A-Za-z0-9-]{20}|-----BEGIN [A-Z ]*PRIVATE KEY|/Users/[A-Za-z]|STORE_PASSWORD=[^ .…$"]'
EXTRA="${PRIVATE_PATTERNS:-}"
if [ -z "$EXTRA" ] && [ -f private/patterns.txt ]; then
  EXTRA=$(grep -v '^\s*\(#\|$\)' private/patterns.txt | paste -sd'|' -)
fi
if [ -n "$EXTRA" ]; then PATTERNS="${PATTERNS}|${EXTRA}"; fi
# The extra patterns are joined to the built-in ones, so one bad pattern would switch them all off: grep exits 2 on an
# invalid regex, which must never read as "no match".
rc=0; echo | grep -qiE "$PATTERNS" 2>/dev/null || rc=$?
[ $rc -le 1 ] || { echo "invalid pattern in PRIVATE_PATTERNS or private/patterns.txt: the scan could not run" >&2; exit 1; }
if [ "${1:-}" = --stdin ]; then
  rc=0; grep -qiE "$PATTERNS" || rc=$?
  if [ $rc = 0 ]; then echo "Private patterns found in the text on standard input." >&2; exit 1; fi
  [ $rc = 1 ] || { echo "the scan of standard input could not run" >&2; exit 1; }
  echo "No private patterns in the text on standard input."
  exit 0
fi
if [ $# -gt 0 ]; then
  [ -d "$1" ] || { echo "not a folder: $1" >&2; exit 1; }
  BASE="$1"
  FILES=$(cd "$BASE" && { find . -type f ! -path './.git/*' | sed 's|^\./||' | grep -v '^scripts/scan-private\.sh$' || true; })
else
  BASE=.
  FILES=$(git ls-files --cached --others --exclude-standard | grep -v '^scripts/scan-private\.sh$' || true)
fi
[ -z "$FILES" ] && { echo "no files to scan"; exit 0; }
# Only files that exist (a deleted file can still be in the index), without the third-party filter lists.
FILES=$(cd "$BASE" && echo "$FILES" | grep -vE '^shared/src/main/assets/filters/[^/]+\.txt$' | while IFS= read -r f; do if [ -f "$f" ]; then echo "$f"; fi; done)
FILES="$FILES"$'\n'"shared/src/main/assets/filters/lists.txt"
FILES=$(cd "$BASE" && echo "$FILES" | sort -u | while IFS= read -r f; do if [ -f "$f" ]; then echo "$f"; fi; done)
[ -n "$FILES" ] || { echo "no files to scan"; exit 0; }
# xargs exits 123 both when a grep found nothing in one batch and when one failed, so grep's error output decides:
# any error (an unreadable file, a bad pattern) fails the scan instead of passing it.
errf=$(mktemp); trap 'rm -f "$errf"' EXIT
HITS=$(cd "$BASE" && { echo "$FILES" | tr '\n' '\0' | xargs -0 grep -nIiE -o "$PATTERNS" 2>"$errf" | cut -d: -f1,2 | sort -u || true; })
if [ -s "$errf" ]; then
  echo "the scan could not run (grep reported an error):" >&2
  head -n 5 "$errf" >&2
  exit 1
fi
# File names count too, and so do keystores and key files.
NAMES=$(echo "$FILES" | grep -iE "$PATTERNS|\.(jks|keystore|p12|pfx|pem|b64)$" || true)
if [ -n "$HITS$NAMES" ]; then
  echo "Private patterns found (file:line, or file name):" >&2
  [ -n "$HITS" ] && echo "$HITS" >&2
  [ -n "$NAMES" ] && echo "$NAMES" >&2
  exit 1
fi
echo "No private patterns in $(echo "$FILES" | wc -l | tr -d ' ') files."
[ -n "$EXTRA" ] || echo "(only the built-in patterns: set PRIVATE_PATTERNS or private/patterns.txt for the rest)"
