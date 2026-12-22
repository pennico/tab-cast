# AGENTS.md — tab-cast

Read README.md first (what it does, how, limits, build/test). This file is how to work on it. Maintainers may keep
local, git-ignored notes and settings in `private/` (e.g. `private/env.sh`, sourced by `tools/env.sh`).

## Rules
- Kotlin, not C, for the apps: Android UI/WebView/media-session APIs have no practical C API (see README). Pure
  per-pixel computation is the exception: `native/` (pure C, host-tested with `make -C native test`, NEON on ARM; JNI
  glue next to the module).
- No secrets in files. Keystores never go into git: the shared debug key comes from `TABCAST_DEBUG_KEYSTORE`, the
  release and F-Droid index keys from `TABCAST_KEYDIR` (`tools/publish-fdroid.sh` decodes them into a temp folder).
  Never regenerate the release keys: installed apps are signed with them.
- No personal data, host names, local addresses or device names in the tree. `scripts/scan-private.sh` must pass
  before every push (it reads local patterns from `private/patterns.txt` or `$PRIVATE_PATTERNS`).
- The F-Droid repo (`pennico/tab-cast-fdroid`) holds only the Tab Cast and Tab Cast TV release APKs, the signed index
  and the metadata (with the What's new texts); user-visible strings in the apps end up there too.
- No task, ticket or review ids, and no private notes, in code, comments, tests, docs or commit messages: the repo is
  public. `scripts/scan-apk.sh` checks built APKs the same way.
- `jstest/out/` (recordings with signed URLs) and yt-dlp JSON dumps stay out of git.
- Keep Tab Cast general: no site rules, header/token tricks or relay tweaks aimed at particular unofficial sites.
  Test on legitimate sources (archive.org, PeerTube, hls.js/Mux samples, TED, YouTube, Dailymotion, news sites).

## Before a release
The tablet and the TV are release-signed. **The tablet only ever gets release builds** from `tools/release.sh`, never
a debug build again: a debug APK (`dist/*-debug.apk`) doesn't install over a release-signed app, and the way round it
(uninstall) loses pairing, settings and the adb grants. In order:
1. Bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts` and `tv/build.gradle.kts` (both apps carry the
   same versionName); CHANGELOG entry.
2. What's new: `tools/fdroid/whatsnew/app-<versionCode>.txt` and `tv-<versionCode>.txt` (plain words, public; both
   apps show them in their updater).
3. `tools/build.sh --pair` (lint 0 issues, all tests green). Run the tests on Linux at least once per release: the
   connection limit tests need more loopback addresses (127.0.0.2, …) than macOS has and are skipped there.
   Optionally re-record and `--replay`; `jstest/run.sh --remote-shot` when the web remote changed.
4. `scripts/scan-private.sh` (and on an unpacked `git archive` of the commit).
5. Commit, then tag the release commit: `git tag -a v<version>`.
6. `tools/release.sh` on that clean, tagged tree: tests again, both release APKs, their checks (signer certificate
   `4ea83c17…`, `THIRD_PARTY.md` naming every native part), `scripts/scan-apk.sh` on both (needs the private
   patterns), and only then `dist/release/` with `SHA256SUMS`. Those are the files for a GitHub release.
   Record the bundled native library versions in the CHANGELOG entry: OpenSSL, SQLite, Expat, zlib and XZ in the
   tablet APK's `libpython.zip.so` (`strings` on `libcrypto.so.3` etc., or THIRD_PARTY.md if youtubedl-android did
   not move), and compare OpenSSL with the latest security release of its series (https://openssl-library.org/news/);
   if it is behind, check whether a newer youtubedl-android ships a newer one and note the gap in the entry.
7. Install on the tablet: `adb install --no-streaming -r dist/release/tab-cast-<v>.apk` (streamed installs fail on
   some devices: "splice failed: EINVAL"). If the tablet ever had to be uninstalled, apply the adb grants again
   (README, Install).
8. `tools/publish-fdroid.sh` (needs the same clean tree at the tag; it runs `tools/release.sh` itself): both apps to
   the update site; installed apps then offer "Update to x.y.z". An APK already published is never replaced.

## Where to look when something fails on the tablet
- App log: Settings → Show log → Share; or `adb pull /sdcard/Android/data/dk.pennico.tabcast/files/tabcast.log`;
  or `adb logcat -s TabCast`. Lines: `probe …` (what each candidate is), `cast to …` (URL, relay or not),
  `TV playback error`, `yt-dlp …`, `scan found …`. Web addresses show as `host/path?…`: turn on Settings › Advanced ›
  Detailed log for full ones (new lines only; turning it off rewrites the files without them). The TV's log is
  always redacted.
- Other lines: `relay: refused <host> (not part of this cast)` (the relay turned down a host outside the cast: a
  stream that fetches from somewhere its playlists don't name), `CRASH on <thread>: …` (an uncaught crash with its
  causes, written before the app closes), `ad blocking: <lists> didn't come; trying again in N h`, `cast service:
  Wi-Fi lock …` (its mode and the Android version), `cast service: wake + Wi-Fi lock off (the TV has been unreachable
  for 10 min)`, `cast service: the TV was unreachable for 2 h (…); ending the cast`, `TV link: unused for 60 s …;
  closing it`, `browser: ignored a non-web address from another app`, `page link not opened …`.
- Reports ("This didn't work") are in `files/reports/<time>/` (`tablet.txt`, `tv.txt`); only the newest 10 are kept.
- Catching wrong/nothing on a site: record it with `jstest/run.sh <name> <url>` and replay (README). The page script
  is `shared/src/main/assets/inject.js`; ranking is `core/Catch.kt` (`score()`, `ranked()`).
- TV can't play it: try long-press → "Cast through the tablet (relay)". If relay works and direct doesn't, the
  site needs something the TV request lacks; a site rule (`headers`, `relay: true`) can say so.
- yt-dlp errors: update yt-dlp (Settings), check the same URL with a desktop yt-dlp; for sites that need
  impersonation (curl_cffi) yt-dlp on Android can't work → resolver `browser`.

## Ad blocking lists
`tools/fetch-filters.sh` refreshes the lists shipped in the APKs (`shared/src/main/assets/filters/*.txt`, plain text:
the APK build strips a `.gz` suffix from assets, which broke 0.2.2–0.3.0; `PackagedListsTest` loads them from the
built APK). Lists marked `download` in `lists.txt` (Peter Lowe's) are never shipped; the apps fetch them. Licences:
THIRD_PARTY.md. Run it before a release that should ship newer lists; `RealListsTest` must still pass.

## Modules
`app` (tablet), `tv` (Tab Cast TV, the browser on the TV), `shared` (catching code + assets both use), `link` (tablet
<-> TV connection, pure JVM), `probe` (mirroring probe; only in the build with `-Pprobe`, e.g. `tools/build.sh
--probe`), `native` (C), `mac` (Tab Cast for Mac, its own make build and version; a Mac release = a published GitHub release
with the three files of `make -C mac dist`: the updater in `mac/src/update.m` looks for `tab-cast-mac-<version>.zip`
plus its `SHA256SUMS` line, signed with the same certificate as before; after `gh release create mac-v<version>`
run `tools/mac-cask.sh <version>` to point the Homebrew cask `Casks/tab-cast-mac.rb` at it (it takes the hash from the
release's own SHA256SUMS), then commit and push; check it on a Mac with `brew style --cask pennico/tab-cast/tab-cast-mac` and
`brew audit --cask --online pennico/tab-cast/tab-cast-mac` (both take the tap name, not a path; `--new` fails by
design: the app isn't notarized, the repo is small and the token ends in `mac`)). A release ships the **pair**
(`tools/build.sh --pair`): tablet and TV versions move together. The link protocol must stay compatible one version
back (the TV may update before the tablet): new message types are ignored by the old side, new kv keys are optional
(e.g. 0.3.3's CMD `id` / `ACK`, HELLO_ACK `acks`, 0.6.1's HELLO_ACK `code`). Since 0.6.1 an unpaired device gets a
HELLO_ACK without the TV's name, app, screen or free space, and may send only PAIR, PING, PONG and BYE.

## Dependencies
Gradle checks every download against `gradle/verification-metadata.xml` (SHA-256) and the wrapper checks the Gradle
distribution's SHA-256. After adding or bumping a dependency: `./gradlew --write-verification-metadata sha256
<tasks of a full build, debug and release>`, then review the diff (only the new versions; the entries for other
operating systems, such as aapt2's, stay). Version floors for libraries a dependency asks for in an old version
(Jackson, Commons on the tablet; Guava on the TV) are in the modules' `build.gradle.kts` with a `because`. A library
change also means `THIRD_PARTY.md` and `python3 tools/make-licences.py` (the in-app licences page; `--check` tells
whether it is up to date).

## Films (0.4.0)
- Cache and server are pure JVM in `link/` (`FilmCache`, `FileServer`): change them with `FilmCacheTest` running
  (`./gradlew :link:test`). The TV side is `tv/TvFilmPlayer.kt` (start, tracks, retries, status; `FilmPlayerTest`,
  `FilmSubtitleTrackTest` with `FilmTestKit`) + `TvFilms.kt` + `FilmSource.kt`.
- Limits (0.6.1): budget = what the film holds + free space − max(256 MB, a quarter of that) (`FilmCache.budgetFor`);
  the first chunk and the last two are never evicted; 96 MB kept behind for rewinds, which a small cache gives up for
  the chunk the player waits for; player retries after 3, 6, 12, 24 s, the count reset after 10 s of good playing;
  buffer 10–20 s, at most 32 MB. No room at the read position: "The TV has only N MB free: free some space on the TV"
  on the TV and as the STATUS error to the tablet.
- On the TV look for `film "…": N MB, M MB already on the TV, F MB free, may use B MB`, `film: waiting for the
  tablet`, `film: player error #n (…); preparing again in N s`, `film: The TV has only N MB free…`; on the tablet
  `file: casting`, `file: stopped serving`, `cast service: wake + Wi-Fi lock on|off`.
- Optional tablet OS settings are adb-level and reversible; document each with its undo line (e.g.
  MANAGE_EXTERNAL_STORAGE for sidecar subtitles).

## Mirroring (0.5.0)
- Sender `app/.../mirror/` (+ `app/src/main/jni/`), receiver `tv/.../TvMirror.kt`. The tablet app builds native code
  (ndk-build); keep `keepDebugSymbols += "**/*.zip.so"` (youtubedl's zip files named .so must not be stripped).
- Logs: tablet `mirror: encoder …`, `mirror: started`, `mirror: 30s, N fps …`, `mirror: stopped (why)`; TV `mirror:
  decoder …`, `mirror: ended (why): {decoded, dropped, soundDelayMs}`. "This didn't work" reports land in the tablet's
  `files/reports/`.
- Probe 2 on the reference tablet: OMX.Exynos.VP8.Encoder works (960x720, 30 fps, ~15 ms, 2.3 Mbit/s), so no libvpx.
  The probe's "full" set (colour aspects, B-frames, prepended header) was refused; the app's own "full" set (constant
  bitrate, real-time priority, latency) is accepted on every Exynos encoder (log: `settings full`). The losses came
  with irregular input: capture timestamps that jumped by seconds on a still screen. Since 0.5.4 the timestamps are
  evenly spaced. c2.android.vp8.encoder crashed the probe's C converter:
  the C code writes only into an own buffer (MirrorEncoder `staging`), never codec memory. `appops PROJECT_MEDIA
  allow` skips Android's capture dialog on that ROM. One VirtualDisplay per projection (Android 14): rotation =
  `resize` + new ImageReader surface.
- c2.android.vp8.encoder with ByteBuffer input fails at its first frame on the reference ROM (gralloc import), so a
  step down to software only ends mirroring there.
- MirrorEncoder is async (MediaCodec.Callback on the mirror thread), never throws after its constructor and reports a
  lost codec once (`onLost`). MirrorService makes a new one (`MirrorRecovery`, pure, `MirrorRecoveryTest` replays
  logged sessions): the same level after 0.3 s, 1 s, 2 s; a step down (software 640x480 15 fps) only to a level that
  has produced frames in this session; stop after 10 losses in a minute, or 5 in a row without a frame over at least
  30 s, with the reason on the tablet and the TV (STATE `why`). Timestamps come from `PtsClock` (evenly spaced), never
  from the capture time. Software at the start only when no hardware VP8 encoder exists; a hardware encoder that
  can't be made (busy) is retried 3 times, then `BUSY`. The policies are pure classes with JVM tests
  (`EncoderRequests`, `MirrorFrames`, `LatestPicture`, `CaptureGeometry`, `MirrorNotice`, `PtsClock`).
- Key frames: the TV asks about once a second while it waits; each ask is answered (at most one per 900 ms): a
  moving screen gets a key frame from the encoder, a still one a replay of the frames since the last key frame
  through the link's control queue (never dropped, paced so the TV's 10-frame queue isn't overrun). When that queue
  does run over, the TV drops it and decodes nothing until a key frame comes.
- Settings › Advanced › Mirroring test options (Prefs `mirrorTier`, `mirrorNoSettingChanges`, `mirrorRefeed`): encoder
  settings Full / Real-time / Minimal, no setParameters while running, re-send the last picture 5/s on a still
  screen. For a device test that tells timestamps vs constant bitrate vs setting changes apart; one change per run.
- Tablet log: `mirror: test options: …` (each start), `mirror: encoder lost: … : <why>` (with the gap before the
  loss, the time since the last picture, the tier and the last setting change with its age), `mirror: encoder back:
  …`, `mirror: the TV asked for a key frame: sending the N frames since the last one again`. TV: a decoder that fails
  is made again after 200 ms, 400 ms, …; 5 failures in 10 s stop mirroring.

## TV updates (0.5.1)
- `tv/TvUpdates.kt` (check daily, install on request), `tv/SelfUpdate.kt` (download + PackageInstaller),
  `link/RepoIndex.kt` (pinned index signature; `RepoIndexTest` uses a copy of the real index in
  `link/src/test/resources`). Never change the pinned fingerprint or the repo URL casually: every installed TV checks
  them.
- TV log: `update: repo has x (code)`, `update: installing …`, `update: install status N`.
- Robolectric tests set `TvUpdates.autoCheck = false` (no network).
- If Robolectric fails with "unable to create native thread", run Gradle with `--max-workers=1`.

## Reference devices
Tablet Samsung Galaxy Tab S2 (SM-T715), LineageOS 21 (Android 14), armeabi-v7a only, 2 GB RAM, no Google apps. TV
Chromecast HD (Android TV 14) with FCast Receiver and Tab Cast TV. Ports: FCast 46899, Cast 8009, Tab Cast TV link
46898, web remote 46897, relay 8642 on the tablet, film server on a random port. Mirroring probe 1: every H.264
encoder an app can use fails on that tablet (Codec2 gralloc import); only OMX.Exynos.VP8.Encoder is a hardware
encoder; MediaProjection → ImageReader 39 fps.
