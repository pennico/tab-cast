#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Publish Tab Cast TV and (0.5.4.1) the tablet app, release-signed, to the F-Droid repo pennico/tab-cast-fdroid
# (GitHub Pages: https://pennico.github.io/tab-cast-fdroid/repo). Both apps update themselves from it. See README
# "Updates through F-Droid".
#
#   tools/publish-fdroid.sh             tools/release.sh (needs a clean tree at the tag v<versionName>: tests, both
#                                       release APKs, their checks), update the index, scan, commit + push, check it
#                                       is served
#   tools/publish-fdroid.sh --dry-run   the same without push (repo left in build/fdroid-checkout for a look). On a
#                                       tree that is not the tag it runs tools/release.sh --untagged, with a warning.
# Every run first resets build/fdroid-checkout to the published state (origin/main), so a dry run's local commit is
# never pushed by a later run.
#
# Both apps are GPL-3.0-or-later with their source on GitHub (the tablet app bundles youtubedl-android, also GPL); the
# repo's metadata links the source. An APK whose file is already in the repo is never replaced: a rebuild of the
# same version has other bytes (AGP writes the git SHA in), and devices may have checked the published one.
#
# Keys: never in git. They come from a secret store, rendered into $TABCAST_KEYDIR:
#   tab-cast-release.p12.b64   app signing key (Tab Cast TV; PKCS12, alias tab-cast)
#   fdroid-repo.p12.b64        F-Droid index signing key (PKCS12, alias fdroid-repo)
#   release.env                TABCAST_RELEASE_STORE_PASSWORD=…, FDROID_REPO_STORE_PASSWORD=…
# They are decoded into a private temp folder that is removed on exit. The F-Droid config (with the index key
# password) is written there too, so nothing secret ever lands in the public repo's checkout.
# fdroidserver: $FDROID (default: `fdroid` on the PATH). Commit author of the repo: $FDROID_GIT_NAME and
# $FDROID_GIT_EMAIL. tools/env.sh may set all of these from a local, git-ignored private/env.sh.
#
# What goes to the public repo: the Tab Cast and Tab Cast TV APKs, the index, metadata/ (names and descriptions), the icon, README.md and
# LICENSE (GPL-3.0). No source, no host names or addresses, no logs. The last 3 versions of each app stay in repo/, older ones go to
# archive/ (fdroid archive_older).
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
DRY=0
for a in "$@"; do case "$a" in --dry-run) DRY=1 ;; *) echo "unknown option $a" >&2; exit 2 ;; esac; done

# shellcheck source=tools/env.sh
. tools/env.sh
ver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
REL=dist/release
if ! git diff --quiet HEAD -- || [ -n "$(git ls-files --others --exclude-standard)" ] || ! git tag --points-at HEAD | grep -qx "v$ver"; then
    if [ $DRY = 0 ]; then
        echo "publishing needs a clean tree at the tag v$ver (git status, git tag -a v$ver): refusing" >&2; exit 1
    fi
    echo "WARNING: dry run on a tree that is not exactly the tag v$ver: these APKs could never be published." >&2
    REL=dist/release-untagged
fi
GIT_NAME=${FDROID_GIT_NAME:-pennico}
GIT_EMAIL=${FDROID_GIT_EMAIL:-313404961+pennico@users.noreply.github.com}
KEYDIR=${TABCAST_KEYDIR:?set TABCAST_KEYDIR to the folder with the release key files (see the top of this script)}
FDROID=${FDROID:-$(command -v fdroid || echo fdroid)}
REPO_SLUG=pennico/tab-cast-fdroid
REPO_URL=https://pennico.github.io/tab-cast-fdroid/repo
CHECKOUT=$ROOT/build/fdroid-checkout
for f in fdroid-repo.p12.b64 release.env; do
    [ -s "$KEYDIR/$f" ] || { echo "missing $KEYDIR/$f (release keys not rendered yet?)" >&2; exit 1; }
done
[ -x "$FDROID" ] || { echo "fdroidserver not found at $FDROID" >&2; exit 1; }

# The commit identity goes public with the repo: it must not match a private pattern (never printed).
printf '%s\n%s\n' "$GIT_NAME" "$GIT_EMAIL" | scripts/scan-private.sh --stdin >/dev/null \
    || { echo "FDROID_GIT_NAME/FDROID_GIT_EMAIL match a private pattern: refusing (use the public noreply identity)" >&2; exit 1; }

tmp=$(mktemp -d); chmod 700 "$tmp"
trap 'rm -rf "$tmp"' EXIT
base64 -d "$KEYDIR/fdroid-repo.p12.b64" > "$tmp/repo.p12"
# release.env: NAME=value lines, read without sourcing (no shell evaluation of the values).
val() { sed -n "s/^$1=//p" "$KEYDIR/release.env" | head -n1; }
REPO_PW=$(val FDROID_REPO_STORE_PASSWORD)
[ -n "$REPO_PW" ] || { echo "release.env lacks the FDROID_REPO_STORE_PASSWORD line" >&2; exit 1; }

# Tests, both release APKs from the tag, their checks and the APK scan (the app key is handled there).
if [ "$REL" = dist/release ]; then tools/release.sh; else tools/release.sh --untagged; fi

echo "== F-Droid repo =="
git_gh() { git -c credential.helper= -c credential.helper='!gh auth git-credential' "$@"; }
if [ -d "$CHECKOUT/.git" ]; then
    # Back to the published state: drops a dry run's local commit and any leftover files.
    git_gh -C "$CHECKOUT" fetch -q origin main
    git -C "$CHECKOUT" reset -q --hard origin/main
    git -C "$CHECKOUT" clean -q -fdx
else rm -rf "$CHECKOUT"; git_gh clone -q "https://github.com/$REPO_SLUG.git" "$CHECKOUT"; fi
work="$tmp/fdroid"; mkdir -p "$work"
for d in repo archive metadata; do mkdir -p "$CHECKOUT/$d"; cp -a "$CHECKOUT/$d" "$work/"; done
cp tools/fdroid/metadata/dk.pennico.tabcast.tv.yml tools/fdroid/metadata/dk.pennico.tabcast.yml "$work/metadata/"
# 0.5.1: "What's new" per version (shown by Tab Cast TV's own updater): tools/fdroid/whatsnew/tv-<versionCode>.txt.
cl="$work/metadata/dk.pennico.tabcast.tv/en-US/changelogs"
for f in tools/fdroid/whatsnew/tv-*.txt; do [ -e "$f" ] || continue; mkdir -p "$cl"; c=${f##*/tv-}; cp "$f" "$cl/$c"; done
# 0.5.4.1: the tablet app's: tools/fdroid/whatsnew/app-<versionCode>.txt.
cla="$work/metadata/dk.pennico.tabcast/en-US/changelogs"
for f in tools/fdroid/whatsnew/app-*.txt; do [ -e "$f" ] || continue; mkdir -p "$cla"; c=${f##*/app-}; cp "$f" "$cla/$c"; done
cp tools/fdroid/icon.png "$work/tab-cast.png"   # repo_icon is relative to the fdroid work folder
# Only APKs that aren't published yet are added; older ones are already in repo/ or archive/ from the checkout.
# F-Droid's file naming: <applicationId>_<versionCode>.apk.
new=
for m in app tv; do
    code=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$m/build.gradle.kts")
    case $m in app) id=dk.pennico.tabcast; a=$REL/tab-cast-$ver.apk ;; tv) id=dk.pennico.tabcast.tv; a=$REL/tab-cast-tv-$ver.apk ;; esac
    n=${id}_$code.apk
    if [ -e "$work/repo/$n" ] || [ -e "$work/archive/$n" ]; then echo "$n is already published: kept as it is"
    else cp "$a" "$work/repo/$n"; new="$new ${n%.apk}"; echo "$n: new"; fi
done
cat > "$work/config.yml" <<CFG
repo_url: $REPO_URL
repo_name: Tab Cast
repo_icon: tab-cast.png
repo_description: >-
  Tab Cast TV, the browser on the TV for Tab Cast. Source: https://github.com/pennico/tab-cast
archive_older: 3
archive_url: ${REPO_URL%/repo}/archive
archive_name: Tab Cast archive
archive_description: Older Tab Cast versions.
archive_icon: tab-cast.png
keystore: $tmp/repo.p12
repo_keyalias: fdroid-repo
keystorepass: $REPO_PW
keypass: $REPO_PW
keydname: CN=Tab Cast F-Droid repo
make_current_version_link: false
CFG
chmod 600 "$work/config.yml"
(cd "$work" && "$FDROID" update --pretty --delete-unknown 2>&1 | grep -v "^WARNING: .*No 'lastUpdated'" ) || { echo "fdroid update failed" >&2; exit 1; }
FPR=$(cd "$work" && python3 - <<'PY'
import json,glob
d=json.load(open('repo/index-v1.json'))
print(d['repo'].get('fingerprint',''))
PY
)
[ -n "$FPR" ] || FPR=$("$JAVA_HOME/bin/keytool" -list -v -storetype PKCS12 -keystore "$tmp/repo.p12" -storepass "$REPO_PW" -alias fdroid-repo 2>/dev/null | sed -n 's/.*SHA256: //p' | tr -d ':' | tr 'A-F' 'a-f')
# status/ is fdroid's run report (tool paths, command line): not for the public repo.
rm -rf "$work/repo/status" "$work/archive/status"
if grep -rlE '/(workspace|tmp|home|Users)/' "$work/repo" "$work/archive" --include='*.json' --include='*.xml' --include='*.html' | grep -q .; then
    echo "local paths in the generated index: refusing to publish" >&2; exit 1
fi
rm -rf "$CHECKOUT/repo" "$CHECKOUT/archive" "$CHECKOUT/metadata"
cp -a "$work/repo" "$work/archive" "$work/metadata" "$CHECKOUT/"
# Never let key material or the config reach the public repo.
if find "$CHECKOUT" -path "$CHECKOUT/.git" -prune -o \( -name '*.p12' -o -name '*.jks' -o -name '*.keystore' -o -name 'config.yml' -o -name '*.b64' \) -print | grep -q .; then
    echo "key material in the checkout: refusing to commit" >&2; exit 1
fi
cp tools/fdroid/README-repo.md "$CHECKOUT/README.md"
# The APKs' licence (GPL-3.0-or-later), so the site carries it next to them; README.md says where their source is.
cp LICENSE "$CHECKOUT/LICENSE"
# The whole checkout as it will be public (text files; the APKs were scanned by tools/release.sh).
scripts/scan-private.sh "$CHECKOUT" || { echo "private patterns in the F-Droid checkout: refusing to commit" >&2; exit 1; }
git -C "$CHECKOUT" add -A
if git -C "$CHECKOUT" diff --cached --quiet; then echo "repo unchanged"; else
    msg="Tab Cast release:${new:- index and metadata update}"
    printf '%s\n' "$msg" | scripts/scan-private.sh --stdin >/dev/null \
        || { echo "the commit message matches a private pattern: refusing" >&2; exit 1; }
    git -C "$CHECKOUT" -c user.name="$GIT_NAME" -c user.email="$GIT_EMAIL" commit -q -m "$msg"
fi
echo
echo "F-Droid repo address: $REPO_URL"
echo "Fingerprint (SHA-256): $FPR"
echo "Add link: $REPO_URL?fingerprint=$FPR"
if [ $DRY = 1 ]; then echo "dry run: not pushed; see $CHECKOUT"; exit 0; fi
git_gh -C "$CHECKOUT" push -q origin HEAD:main
echo "== waiting for GitHub Pages =="
want=$(sha256sum "$CHECKOUT/repo/index-v1.jar" | cut -d' ' -f1)
for i in $(seq 1 40); do
    got=$(curl -fsSL "$REPO_URL/index-v1.jar" 2>/dev/null | sha256sum | cut -d' ' -f1 || true)
    [ "$got" = "$want" ] && { echo "served: $REPO_URL/index-v1.jar (after ~$((i * 15)) s)"; exit 0; }
    sleep 15
done
echo "GitHub Pages hasn't served the new index after 10 min; check the Pages build: gh api repos/$REPO_SLUG/pages/builds/latest" >&2
exit 1
