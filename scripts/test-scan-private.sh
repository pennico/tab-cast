#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Tests for scripts/scan-private.sh: exit codes and output for an empty folder, a folder without the filter list
# index, a clean folder, a hit (file:line only, never the matching text), a hit in a file name, a skipped binary file
# and --stdin. Uses its own PRIVATE_PATTERNS, so private/patterns.txt is not read.
#   scripts/test-scan-private.sh      prints one line per case and "all N passed", exit 1 on the first failure
set -euo pipefail
cd "$(dirname "$0")/.."
SCAN=$PWD/scripts/scan-private.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# The test's own pattern, and a built-in one built at run time so this file holds no match itself.
export PRIVATE_PATTERNS='tcscantest[0-9]{3}'
marker="tcscantest$((100 + 23))"
lan=$(printf '%s.%s.%s.%s' 192 168 7 7)
n=0
fail() { echo "FAIL: $*" >&2; exit 1; }
# run <dir or --stdin> [stdin]: sets rc, out (stdout) and err (stderr)
run() {
    local input=${2:-}
    rc=0
    printf '%s' "$input" | "$SCAN" "$1" >"$tmp/out" 2>"$tmp/err" || rc=$?
    out=$(cat "$tmp/out"); err=$(cat "$tmp/err")
}
ok() { n=$((n + 1)); echo "ok $n - $*"; }

d=$tmp/empty; mkdir -p "$d"
run "$d"
[[ $rc = 0 && $out == *"no files to scan"* ]] || fail "empty folder: rc=$rc out=$out err=$err"
ok "empty folder: exit 0, no files to scan"

d=$tmp/nolists; mkdir -p "$d"; echo hello > "$d/README.md"
run "$d"
[[ $rc = 0 && $out == *"No private patterns in 1 files"* ]] || fail "folder without lists.txt: rc=$rc out=$out err=$err"
ok "folder without the filter list index: exit 0, scanned (not a silent exit)"

d=$tmp/clean; mkdir -p "$d/shared/src/main/assets/filters" "$d/sub"
echo "plain text" > "$d/sub/a.txt"
echo "# index" > "$d/shared/src/main/assets/filters/lists.txt"
echo "$lan" > "$d/shared/src/main/assets/filters/third-party.txt"   # third-party lists are skipped
run "$d"
[[ $rc = 0 && $out == *"No private patterns in 2 files"* ]] || fail "clean folder: rc=$rc out=$out err=$err"
ok "clean folder: exit 0, No private patterns (third-party filter list skipped)"

d=$tmp/hit; mkdir -p "$d"
printf 'first line\nsecond %s line\nthird\n' "$marker" > "$d/a.txt"
printf 'x\ny\nz %s\n' "$lan" > "$d/b.txt"
echo "clean" > "$d/c.txt"
run "$d"
[ $rc = 1 ] || fail "hit: rc=$rc (want 1)"
[[ $err == *"a.txt:2"* && $err == *"b.txt:3"* ]] || fail "hit: no file:line in: $err"
[[ $err$out != *"$marker"* && $err$out != *"$lan"* ]] || fail "hit: the matching text was printed"
[[ $err != *"c.txt"* ]] || fail "hit: a clean file was listed"
ok "hit: exit 1 with file:line only"

d=$tmp/name; mkdir -p "$d"; echo hello > "$d/$marker.txt"; echo k > "$d/release.p12"
run "$d"
[[ $rc = 1 && $err == *"release.p12"* ]] || fail "file name: rc=$rc err=$err"
ok "pattern or key file in a file name: exit 1"

d=$tmp/binary; mkdir -p "$d"; printf '\000\001%s\000' "$marker" > "$d/blob.bin"
run "$d"
[ $rc = 0 ] || fail "binary: rc=$rc (binary files are documented as skipped)"
ok "binary file: skipped (scan-apk.sh covers built APKs)"

run "$tmp/missing"
[ $rc = 1 ] || fail "missing folder: rc=$rc"
ok "missing folder: exit 1"

run --stdin $'Some Name <someone@example.org>\nTab Cast release: 1.0'
[ $rc = 0 ] || fail "--stdin clean: rc=$rc err=$err"
run --stdin "Release by $marker"
[[ $rc = 1 && $err$out != *"$marker"* ]] || fail "--stdin hit: rc=$rc"
ok "--stdin: exit 0 clean, exit 1 on a match without printing it"

echo "all $n passed"
