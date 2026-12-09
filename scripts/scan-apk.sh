#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Scans built APKs for private patterns. scripts/scan-private.sh skips binary files, so this turns an APK's contents
# into text first and runs scan-private.sh over that:
#   - the string tables of classes*.dex and of the native libraries (lib/*/*.so), with `strings`
#   - the resource strings (`aapt2 dump strings`) and the manifest (`aapt2 dump xmltree`), when aapt2 is on the PATH
#     (tools/env.sh puts the SDK's build-tools there)
#   - every text file in the APK (assets, META-INF, …) as it is; the third-party filter lists (assets/filters/<list>.txt,
#     full of addresses) are skipped as in the source scan, assets/filters/lists.txt is kept
#   - the strings of any other binary entry
# Bundled archives inside the APK (e.g. lib/*/libpython.zip.so, compressed third-party code) are not unpacked: only
# their readable strings are scanned.
# Prints file names (<apk>: <entry>.txt:<line>), never the matching text. Exit 0: all clean; 1: a match or an error.
#
# Third-party code and R8's short generated names can contain a short private pattern by chance. After checking such
# hits yourself (--keep), --accept records them in the git-ignored private/scan-apk-allow.txt as SHA-256 hashes of
# the matching lines (never the text; the file stays private because the hashes would tell which public strings
# match a private pattern). Listed lines are counted as "known", not as hits.
#   scripts/scan-apk.sh [--keep <dir>] [--accept] <apk>...
#     --keep <dir>   leave the extracted text in <dir>/<apk name>/ for a look at the reported lines
#     --accept       add every hit to private/scan-apk-allow.txt (only after you checked them) and exit 0
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
ALLOW=$ROOT/private/scan-apk-allow.txt
KEEP=; ACCEPT=0
while [ $# -gt 0 ]; do
    case $1 in
        --keep) KEEP=${2:?--keep needs a folder}; shift 2 ;;
        --accept) ACCEPT=1; shift ;;
        --) shift; break ;;
        -*) echo "unknown option $1" >&2; exit 2 ;;
        *) break ;;
    esac
done
[ $# -gt 0 ] || { echo "usage: scripts/scan-apk.sh [--keep <dir>] [--accept] <apk>..." >&2; exit 2; }
command -v strings >/dev/null || { echo "scan-apk: 'strings' (binutils) is needed" >&2; exit 1; }
AAPT2=$(command -v aapt2 || true)
[ -n "$AAPT2" ] || echo "scan-apk: aapt2 not on the PATH: resource strings and the manifest are scanned as raw strings only" >&2
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
rc=0
for apk in "$@"; do
    [ -f "$apk" ] || { echo "scan-apk: no such file: $apk" >&2; exit 1; }
    name=${apk##*/}
    x="$tmp/x"; t="$tmp/text"
    rm -rf "$x" "$t"; mkdir -p "$x" "$t"
    # Python's zipfile refuses entries that would land outside the target folder.
    python3 -I -m zipfile -e "$apk" "$x"
    (cd "$x" && find . -type f | sed 's|^\./||' | sort) > "$tmp/entries"
    while IFS= read -r e; do
        case $e in
            assets/filters/lists.txt) ;;
            assets/filters/*.txt) continue ;;                    # third-party filter lists, downloaded verbatim
        esac
        mkdir -p "$t/$(dirname "$e")"
        if grep -Iq . "$x/$e" 2>/dev/null || [ ! -s "$x/$e" ]; then cp "$x/$e" "$t/$e"
        else strings -a -n 6 "$x/$e" > "$t/$e.strings.txt"; fi
    done < "$tmp/entries"
    if [ -n "$AAPT2" ]; then
        "$AAPT2" dump strings "$apk" > "$t/resources.arsc.aapt2.txt"
        "$AAPT2" dump xmltree --file AndroidManifest.xml "$apk" > "$t/AndroidManifest.xml.aapt2.txt"
    fi
    if [ -n "$KEEP" ]; then mkdir -p "$KEEP"; rm -rf "${KEEP:?}/$name"; cp -a "$t" "$KEEP/$name"; fi
    if out=$("$ROOT/scripts/scan-private.sh" "$t" 2>&1); then
        echo "$name: ${out%%$'\n'*}"
        continue
    fi
    new=(); known=0
    while IFS= read -r hit; do
        [ -n "$hit" ] || continue
        f=${hit%:*}; l=${hit##*:}
        if [ "$f" != "$hit" ] && [[ $l =~ ^[0-9]+$ ]] && [ -f "$t/$f" ]; then
            h=$(sed -n "${l}p" "$t/$f" | sha256sum | cut -d' ' -f1)
            if [ $ACCEPT = 1 ]; then
                mkdir -p "${ALLOW%/*}"; grep -qx "$h" "$ALLOW" 2>/dev/null || echo "$h" >> "$ALLOW"; known=$((known + 1)); continue
            fi
            if grep -qx "$h" "$ALLOW" 2>/dev/null; then known=$((known + 1)); continue; fi
        fi
        new+=("$hit")
    done < <(echo "$out" | grep -v -e '^Private patterns found' -e '^(only the built-in')
    if [ ${#new[@]} -gt 0 ]; then
        rc=1
        echo "$name: private patterns found in the APK's text (file:line; $known more known in the allow list):" >&2
        for h in "${new[@]}"; do echo "  $name: $h"; done >&2
    elif [ $ACCEPT = 1 ]; then
        echo "$name: $known hit(s) recorded in private/scan-apk-allow.txt"
    else
        echo "$name: no new private patterns ($known known, listed in private/scan-apk-allow.txt)"
    fi
done
[ $rc = 0 ] || echo "Check the lines (--keep <dir>); if they are third-party or generated names, record them with --accept." >&2
exit $rc
