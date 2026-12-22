# Changelog

## Unreleased (Tab Cast for Mac)

1. **Homebrew.** This repository is a tap with a cask for Tab Cast for Mac: `brew tap pennico/tab-cast
   https://github.com/pennico/tab-cast`, then `brew install --cask pennico/tab-cast/tab-cast-mac` (0.7.1). The first launch still
   needs Open Anyway once. `tools/mac-cask.sh <version>` points the cask at a new Mac release.

## 0.7.1 (2026-12-20, Tab Cast for Mac): updates itself

Tab Cast for Mac only.

1. **Check for Updates…** in the menu, and a check once a day: when a newer Tab Cast for Mac is on the GitHub releases
   page, the menu starts with "Update to Tab Cast …". Install and Restart downloads it, puts it in place of the app
   and opens it again. Permissions (screen recording, accessibility) stay, because the new app must be signed like
   the one that runs. A download that doesn't match the release's SHA256SUMS, or an app signed by anyone else, is
   not installed. A copy built without the signing certificate only opens the release page. Turn the daily check
   off with `defaults write dk.pennico.tabcast.mac checkUpdates -bool NO`.
2. `make dist` makes the release files as they are uploaded (`tab-cast-mac-<version>.zip`, `INSTALL-mac.txt`,
   `SHA256SUMS`) and refuses an app signed ad hoc, which the updater of the released versions would not accept.

## 0.7.0 (2026-12-16, Tab Cast for Mac): Chromecasts without Google TV

Tab Cast for Mac only; the tablet and TV apps are unchanged. Tested on a Chromecast 2nd gen.

1. **A Chromecast as the TV.** "Choose the TV" lists the Chromecasts on the Wi-Fi next to the Tab Cast TV. Nothing is
   installed on the Chromecast: the Mac uses the receivers every Chromecast has.
2. **Cast a window, the screen or a second screen** to it (Cast Streaming, H.264). The qualities are Film (1080p,
   0.4 s behind), Smooth (1080p, 0.2 s) and Light (720p, 0.1 s). The Mac's sound plays on the TV (Opus).
3. **Cast a File…** plays a film or a song from the Mac. Subtitle files with the same name come along: SubRip,
   WebVTT, SSA/ASS, SAMI, MicroDVD, MPL2, SubViewer and TTML, in any of the usual encodings. Subtitles inside the
   film are in the Subtitles menu too. The controls are Pause/Play, Back 10 s, Forward 30 s, Go To…, and the Mac's
   media keys.
4. **Films a Chromecast can't play** (MKV, AVI, HEVC, 10-bit, 4K, AC3/DTS sound) are converted on the Mac while
   they play, with ffmpeg from Homebrew (`brew install ffmpeg`, optional). You can still seek anywhere.
5. **Send This Tab to the TV, Send a Link… and Services ▸ Send to the TV with Tab Cast** send a web page's video to
   a Chromecast. yt-dlp (`brew install yt-dlp`, optional) finds the video and the Mac converts it. The page's
   subtitles are offered. A site's cookies and tokens go only to that site: the Mac reads the video through a local
   relay that keeps them there. For a Tab Cast TV these items open the page on the TV, as before.
6. **TV volume and Mute** in the menu while casting to a Chromecast. When another device takes the Chromecast over,
   Tab Cast stops by itself and says so.
7. **Check This Mac for Casting** also lists the Chromecasts it finds (whether each one answers) and whether
   ffmpeg and yt-dlp are installed.

## 0.6.2 (unreleased, both apps): small repairs to mirroring, the relay and the TV's servers

1. **Mirroring that shows nothing ends with a reason.** When the tablet's video encoder fails again and again without
   ever making a picture, and each one takes several seconds to fail, mirroring now stops after five of them in a row
   (over at least 30 s) instead of going on with a black TV. Quick losses are handled as before.
2. Every buffer the encoder gets has its own timestamp, one frame time after the last, also an empty one after a
   picture that couldn't be converted.
3. **The TV no longer shows a smeared picture after it fell behind.** When it had to drop waiting pictures, it waits for
   a complete one and asks for it again about once a second.
4. The TV's reason for ending mirroring is shown on the tablet again when the same thing happens twice.
5. **The relay** treats an IPv6 address that stands for a local IPv4 one (NAT64, 6to4, IPv4-compatible) as local. A
   plain http stream from the internet is fetched from the address that was checked, so a name that changes its address
   in between (DNS rebinding) doesn't lead into the local network; over https the certificate check already stops that.
   A redirect between two sites under a shared name (`co.uk`, `github.io`) no longer counts as the same site, so no
   cookies go along. An error of any kind in one request ends only that connection.
6. **One failed connection no longer ends a server.** The web remote, the link, the film server and the relay stopped
   listening until the app was restarted when Android couldn't hand them a connection once (too many open files). They
   try again now.
7. For maintainers: `scripts/scan-apk.sh` and `scripts/test-scan-private.sh` work on macOS.

## 0.6.1 (2026-12-10, both apps): safer on the Wi-Fi, steadier films and mirroring, Check for updates on the TV

Tab Cast for Mac: unchanged (0.6.0). Tablet versionCode 20, Tab Cast TV versionCode 18.

**Upgrading.** 0.6.1 installs over 0.6.0 (both release-signed; the apps offer it themselves). After **any** uninstall
of the tablet app (for example to move from a debug build to a release build), Android forgets the adb grants: apply
again the ones you use (the capture dialog skip and the dimming overlay for Mirror screen, folder access for
same-name subtitle files):

```sh
adb shell appops set dk.pennico.tabcast PROJECT_MEDIA allow
adb shell appops set dk.pennico.tabcast SYSTEM_ALERT_WINDOW allow
adb shell appops set --uid dk.pennico.tabcast MANAGE_EXTERNAL_STORAGE allow
```

Undo: the same lines with `default` instead of `allow`. An uninstall also loses pairing and settings, and "Install
unknown apps" for the self-update (Android asks again).

### Tab Cast TV

1. **Check for updates works.** In 0.6.0 the start screen's button did nothing when no update was known. Now it
   checks and says "Looking for an update…", then "Tab Cast TV x is up to date" or offers the update. Pressed during
   the daily check, it waits for that check's answer. The web remote's button moved into its new **This TV** card.
2. **Forget logins on this TV**: on the start screen ("Forget logins…", after a yes) and in the web remote's This TV
   card (paired devices only). It signs the TV's browser out of every site: cookies, stored site data, form data and
   HTTP logins. Logins the tablet sends ("Open on the TV with my login") now expire after 30 days.
3. **The TV may sleep on the start screen.** The screen is kept on only while a page, video, film or mirrored screen
   shows, so the TV's screensaver or sleep starts after its own timeout. The link to the tablet and the web remote
   stay open meanwhile: a cast wakes the screen and brings Tab Cast TV to the front. If Android doesn't let it come to
   the front, the tablet says "Tab Cast TV isn't open on the TV: open it there, then cast again". New permission
   `WAKE_LOCK` (a 5 s screen wake for such a cast).
4. **Web remote: film and mirror controls.** While a film plays or a screen is mirrored, the page buttons go away and
   the remote shows Vol −/+ and one Stop ("Stop the film" / "Stop mirroring"); a film adds Sound and Subtitles
   selects (Subtitles has Off; tracks the TV can't play are greyed out). Mirroring shows "Showing the tablet's screen"
   (or the Mac's). The selects follow the TV: a track it turns down jumps back.
5. **Films keep playing when the page renderer dies.** If Android ends the TV browser's renderer during a film,
   mirroring or the TV player, a new browser view takes its place and the picture goes on; Back reloads the lost page.
6. **A subtitle file chosen during a film no longer restarts it**: the position, a pause and the chosen sound track
   are kept. The same film cast again from a restarted tablet app plays on without a reload when its subtitles are the
   same; if the new subtitles can't be fetched, the TV says so and keeps the old ones.
7. Notes on the start screen sit in the bottom bar, never over a button. The TV's data is excluded from cloud backup
   and device transfer.

### Tablet

1. Check for updates is unchanged since 0.6.0 (⋮ menu or sidebar › Check for updates opens Settings › Updates and
   checks); the TV remote's "Check the TV for updates" now gets an answer from a TV that has none to offer (see Tab
   Cast TV 1). Nothing installs until someone presses Update.
2. **Links to other apps only after a tap.** A page can open another app (store, maps, …) only from the main page,
   after your tap (or a redirect that tap started, within 5 s), and only after "Open in <app>?"; never into Tab Cast
   itself, and one question at a time. Addresses handed in by other apps must be web addresses (http/https).
3. **A page that crashes no longer loops.** After a renderer crash, or a second loss within a minute, the browser shows
   "The page closed the browser" with Reload instead of reopening the page again and again. The page is paused while
   Tab Cast is in the background (not during full-screen video).
4. **Cast to TV from other apps**: a video link opened with Tab Cast asks "Cast this video to the TV?" first (a share
   still casts at once). `file:` links are no longer taken (apps send `content:` links; Cast a file is unchanged).
5. **A moved TV is taken only by its name.** When the saved TV isn't at its address, a found device with the same
   name is used; any other one is offered with "Your TV wasn't found at its address … use it?", and No keeps the saved
   TV. The first-run scan saves a TV without asking only when exactly one answered.
6. **An unreachable TV no longer holds the tablet for days.** During a cast to a TV that can't be reached, the wake and
   Wi-Fi locks go after 10 min (back when the TV answers), reconnects slow down to minutes, and the cast ends after
   2 h when the TV refuses the connection (Tab Cast TV not running) or 6 h otherwise, with a notification. This holds
   for FCast and Chromecast casts too.
7. An unused link to Tab Cast TV (no page open on it, no remote, no mirroring) closes after 60 s and reconnects when
   needed. Stop during "Sending…" leaves nothing behind (no relay, no error, no question), and a cast that fails during
   set-up ends at once.
8. **TV remote**: tracks marked "can't play here" are greyed out, and a tap explains and offers "Choose a subtitle
   file"; while mirroring there is no seek or play/pause (also not in the notification or on the lock screen: only
   Stop); a paused film says paused; "Choose a subtitle file…" works after an app restart.
9. **One Remote** in the menu, bottom bar and sidebar: it opens the right remote for what plays. Page items are greyed
   out on the start page; "Find the video with yt-dlp" starts at once.
10. **yt-dlp updates are checked before use**: the file must come from yt-dlp's own GitHub release, have the listed
    size and match the release's SHA2-256SUMS; otherwise the old yt-dlp stays ("Not updated: …"). The swap waits for a
    running yt-dlp. Newer Jackson, Commons Compress, Commons IO and Commons Lang replace the old versions
    youtubedl-android asks for.
11. yt-dlp gets its own copy of the page cookies per run, deleted afterwards. The app's data is excluded from cloud
    backup and device transfer.

### Mirroring

1. **Recovery stays on the hardware encoder.** A lost encoder is made again at the same level after 0.3 s, 1 s, 2 s;
   mirroring steps down only to a level that has already produced frames and stops after about 10 losses in a
   minute. The software encoder is used only when the tablet has no hardware VP8 encoder, or once it has produced
   frames. A hardware encoder that exists but is busy at the start (another app plays video) is tried 3 times, then
   mirroring stops with "video chip busy".
2. **The last change reaches the TV**: the newest picture is kept and sent when the encoder can take it, so a still
   screen after typing or scrolling shows its final state. Every key-frame request from the TV is answered (at most
   about once a second), and the TV asks again about once a second while it waits, also on a still screen.
3. **Plain reasons on the tablet** for a failed start, a declined capture, a missing overlay permission, a lost link,
   Android ending the capture and the TV's own stop reason ("The TV says: …"). Settings has a Mirror screen group for
   the overlay permission.
4. **Settings › Advanced › Mirroring test options** (off by default, for a test when the picture keeps stopping):
   encoder settings Full / Real-time / Minimal, "Never change the encoder's settings while it runs", and "On a still
   screen, send the last picture again 5 times a second". Each start logs `mirror: test options: …`.
5. On the TV, a mirror decoder that fails is made again (200 ms, 400 ms, …); after 5 failures in 10 s mirroring stops
   with a note, and the tablet sees it.

### Films

1. **Films start on a fuller TV.** The free-space margin is now a quarter of what the film may use (cached + free), at
   least 256 MB, instead of a fixed 1 GB. With no room left, the TV shows "The TV has only N MB free: free some space
   on the TV", and the tablet's remote and notification say the same; it clears on Back, Close or mirroring.
2. The first chunk and the **last two** chunks (container header and index) are never evicted; a small cache gives up
   rewind bytes for the chunk the player waits for instead of stalling.
3. The download limit holds past 1.15 GB, a lowered limit no longer pauses for minutes, and a seek is served after
   the current pause.
4. Player errors: the count starts over once the film has played 10 s past the last one; retries wait 3, 6, 12, then
   24 s. The film buffer is 10–20 s, at most 32 MB. Opening a film (and deleting the previous one) no longer happens on
   the TV's main thread.
5. A chosen sound track the TV can no longer play (say the sound system that passed DTS through was switched off)
   no longer ends the film: the choice is dropped and the film plays on with a track the TV can play.

### Security and privacy (both apps)

1. **The relay serves only its own cast**: the stream, the page and the hosts the cast's own playlists name (and
   same-site redirects of those). Anything else gets 403 before any request or cookie lookup. The browser's cookies go
   only to the cast's own hosts, and so do the page's Authorization and token headers (when checking a video, they
   are dropped on a redirect to another site, as a browser does). Addresses on the local network are refused unless
   the stream itself is on it. A relay session ends after 2 h without requests (a running transfer counts as
   activity).
2. **Other devices on the Wi-Fi can't crash Tab Cast TV.** An unpaired device may only pair (small messages, closed
   after 3 min); handshakes, unpaired links and queues are capped; the link, the web remote and the film and relay
   servers limit request heads and connections and catch every error on a connection.
3. **Pairing lockouts grow**: 60 s, then doubling up to an hour. After 3 lockouts only "Pair a device" on the TV
   shows a code, and pressing it ends a lockout. A code typed after the TV closed an unpaired link pairs at the first
   try; while pairing is locked the tablet shows the TV's real answer (wait N seconds).
4. **The web remote answers only by the TV's address or a local name** (another name gets 421), refuses a POST from
   another site (403), and a POST with a body must be JSON: `POST /api/open` needs `Content-Type: application/json`.
5. Pages in either app can't load `file:` or `content:` addresses, and a frame can't pose as the page to the player
   commands.
6. README has a new section "Network and privacy": what crosses the Wi-Fi unencrypted, and every host the apps contact.

### Ad blocking and catching

1. The player's own fetch/XHR requests for segments and playlists are no longer taken for ad videos; exceptions for
   embedded players apply on the frame's page as well as the top page; `$redirect` rules for simple resources answer
   with a tiny neutral body instead of a block; the pattern matcher runs in linear time.
2. Lists that didn't download are retried after 6, 12 and 24 h (log: `ad blocking: <lists> didn't come; trying again
   in N h`), then with the weekly update.
3. **Portrait videos keep 1080p**: the quality limit applies to the short side. Ultra-wide variants wider than
   1920 are left out at the 1080p limit.
4. Files named like `Documentary_part1.mp4` or `lecture-part-2.mp4` are whole videos, not segments; a shared direct
   link that looks like a segment is probed and cast when it answers like a file.

### Logs

1. **Web addresses in the logs lose their query string and fragment** (`host/path?…`), in the file, Settings › Log and
   logcat, unless Settings › Advanced › **Detailed log** is on (tablet only; the TV is always redacted). Logs from older
   versions are rewritten once at the first start; turning Detailed log off rewrites the logs and saved reports.
2. Only the newest 10 "This didn't work" reports are kept. One background writer; the log moves to `.old.log` at
   2 MB while running; a crash is logged as `CRASH on <thread>` with its causes before the app closes.

### Build and release

1. `tools/build.sh` names debug APKs `dist/tab-cast-<v>-debug.apk` and `dist/tab-cast-tv-<v>-debug.apk`: they don't
   install over the release-signed apps.
2. **`tools/release.sh`** builds both release APKs only from a clean tree whose HEAD is the tag `v<version>`, runs the
   tests, checks them (`tools/check-release-apk.sh`: versions, the release certificate, filter lists, native library,
   every native part named in `THIRD_PARTY.md`) and scans the APKs' strings (`scripts/scan-apk.sh`, with the private
   patterns), and only then writes `dist/release/tab-cast-<v>.apk`, `tab-cast-tv-<v>.apk` and one `SHA256SUMS`. A
   failed check leaves no release files. `--untagged` is a trial run into `dist/release-untagged/`. The private-pattern
   scan fails when a pattern is invalid or a file can't be read, instead of passing.
3. `tools/publish-fdroid.sh` refuses an untagged or changed tree, uses `tools/release.sh`, starts from the published
   state every time, and scans the F-Droid checkout, its commit identity and message before committing.
4. The Gradle wrapper checks the Gradle download's SHA-256, and every dependency is checked against
   `gradle/verification-metadata.xml`. Tab Cast TV uses Guava 33.8.0-android. The native library builds the same from
   any checkout folder.
5. The mirroring probe is built only on request (`-Pprobe`, `tools/build.sh --probe`).
6. **Licences and source code** page in both apps (tablet Settings › Help, Tab Cast TV's start screen): Tab Cast's
   licence and source address, every library with its version, licence and source (including each library of the
   bundled Python build and each Rust crate of the FCast SDK), the notices they ask for and the full licence texts; made from `THIRD_PARTY.md` by `tools/make-licences.py`. SPDX lines in the build scripts,
   manifests and the web remote page too. `jstest/run.sh --remote-shot` checks the web remote in every state.

### Compatibility

- The link stays one version backward-compatible: HELLO_ACK has a new optional key `code` (whether the TV's pairing
  code is new or the same), and an unpaired device no longer gets the TV's name, app version, screen or free space
  (a tablet that pairs inside that link shows the found name and a 16:9 preview until its next connect).
- The ad-blocking engine cache is format v2: the lists are compiled again once after the update.

## 0.6.0 (2026-12-03, both apps and Tab Cast for Mac): the 0.6 previews as a release, one icon

1. **0.6.0 = 0.6.0-dev3 as a release** (no other code changes): the new look of both apps (dev3), sound sooner and
   "Check for updates" everywhere (dev2), and the Mac's screen on the TV with **Tab Cast for Mac** (dev1, dev2).
2. **One icon for every app**: the tablet app, Tab Cast for Mac (which had none) and the update repo use Tab Cast TV's
   icon, a light-blue screen with a play triangle on dark slate. The Mac's menu bar shows the same screen with a play
   triangle (filled while casting). Source: `tools/icon/` (SVG + `make-icons.sh` for the Mac `.icns` and the repo icon).

## 0.6.0-dev3 (2026-11-28, preview of both apps): the new look

1. **One look for both apps** (`shared/…/look/Look.kt`: own colours and gradients drawn in code, the system font, no
   images): brushed-grey bars, round glossy transport buttons, a green-grey status panel ("LCD"), a blue-grey
   sidebar with small grey capitals, striped lists with a blue selection, slim bottom bars. Light only.
2. **Tablet: a new main window.** Toolbar: −30 · −10 · play/pause · +10 · +30, the LCD (what plays on the TV, where,
   its state; tap the time line to jump; idle: the page and "Ready to cast to …"), the TV's volume. Sidebar: Cast
   (This page, A file, The tablet's screen), TVs (tap one to cast to it from now on, hold it for the TV list), More
   (Tab Cast TV remote, Ad blocking, Settings, Log, Check for updates). The address row has the Cast button (blue
   once the page played a video). Bottom bar: Remote…, Stop, status, + Add to start page. In a narrow window
   (portrait) the sidebar folds away behind a button. The buttons work for a direct cast, a page or file on Tab Cast
   TV and mirroring. The start page, the Cast list and the remote screen use the look too.
3. **Tab Cast TV: a new start screen.** Top bar with the LCD (Ready / Tablet connected) and the web remote's address;
   sidebar Watch (Sites, Recent, Test videos), Paired devices (select one to remove it), Pair a device…, Check for
   updates; a striped list the D-pad moves through (OK opens, hold OK removes from Sites or Recent). The player, the
   mirror view and the web remote are unchanged.

## 0.6.0-dev2 (2026-11-28, preview of both apps): sound sooner, "Check for updates" everywhere

1. **A mirrored screen's sound and picture come out ~0.1 s sooner.** The TV's sound buffer (0.1 s) filled after a
   network burst, or when the sender's clock ran a little fast, and never emptied; the picture waits for the sound,
   so everything stayed ~90 ms late. Once the sound plays, Tab Cast TV now skips a 20 ms piece when more than 50 ms
   waits (never below what the TV's sound hardware needs), and on Android 12+ it starts after ~40 ms instead of a
   full buffer. The TV log's mirror stats show `soundSkipped`.
2. **"Check for updates" in both apps**: always on Tab Cast TV's start screen (it becomes "Update to x.y.z" when
   there is one) and in the browser remote; in the tablet's main menu (opens Settings › Updates and checks), and
   "Check the TV for updates" in the tablet's TV remote (older TVs answer it too).
3. **Tab Cast for Mac** (`mac/`, menu bar, macOS 13+, Apple silicon and Intel; built from source for now):
   Send This Tab to the TV, Cast a Window, Cast the Whole Screen, and **Use the TV as a Second Screen** (a 1920x1080
   screen of its own, right of the Mac's; Move a Window to the TV). The cast app's sound plays on the TV and is muted
   on the Mac at its source (macOS 14.2+). **Check This Mac for Casting** saves a short report (model, macOS,
   hardware encoders with a 1080p speed test, what works) to Downloads; `make dist` zips the app with the steps to
   open it on another Mac.

## 0.6.0-dev1 (2026-11-26, Tab Cast TV preview): the Mac's screen on the TV

1. **Tab Cast TV shows a Mac's screen** sent by Tab Cast for Mac (in development; `mac/probe/` for now): H.264 or HEVC
   in full HD from the Mac's hardware encoder, decoded by the TV's hardware decoder in low-latency mode, with the
   Mac's sound. The link's VIDEO_CONFIG takes `codec=h264|hevc` and `source=mac`; HELLO_ACK lists `codecs` (what the
   TV decodes at 1080p60), so a sender picks HEVC only where it works. Older senders and the tablet are unchanged.
2. `link/AnnexB.kt`: the parameter sets of a key frame go to the decoder once as codec config.

## 0.5.4.1 (2026-11-26): the tablet app updates itself

1. **Tab Cast (tablet) updates without a cable**, like Tab Cast TV: it reads the same signed update site at start and
   once a day, shows a newer version in Settings › **Updates** and as a notification, and installs it when you press
   Update (download, SHA-256 from the signed list, Android's installer, which checks the signer). Android asks once to
   allow "Install unknown apps" for Tab Cast. The installer code is shared by both apps now (`shared/…/update/`).
2. The update site now carries the tablet APK as well; `tools/publish-fdroid.sh` publishes both apps and never
   replaces an APK that is already published. Tab Cast TV is unchanged (0.5.4).

## 0.5.4 (2026-11-26): subtitles that don't stop the film, more subtitle formats, steadier Mirror screen

1. **A subtitle or sound track the TV can't play no longer freezes the film.** Choosing one used to force it on; the
   player failed, and every retry failed again with the same track until subtitles were turned off. Now the TV
   refuses such a track with a note and keeps the current one, and a subtitle track that fails while playing is
   turned off while the film goes on. The tablet's Subtitles…/Sound… explain a track marked "can't play here" and
   offer "Choose a subtitle file" instead.
2. **DVD subtitles (VobSub) inside films now show**: Tab Cast TV moves from Media3 1.4.1 to 1.9.4. Films can also
   carry SubRip, SSA/ASS, WebVTT, TTML, Blu-ray PGS and DVB subtitles.
3. **More subtitle files**: MicroDVD and SubViewer (`.sub`), YouTube `.sbv`, SAMI `.smi` and MPL2 are converted to
   SubRip on the tablet (so older TV versions show them too); TTML/DFXP goes to the TV as it is. SubRip files with a
   dot before the milliseconds or without cue numbers, which were accepted but showed nothing, are rewritten in the
   strict form. Picture subtitle files (VobSub `.idx`/`.sub`) are refused with a plain message.
4. **Mirror screen keeps going after a lost encoder.** It used to step down to the software VP8 encoder after three
   losses within a minute, and on some tablets that encoder never produces a frame, so mirroring stopped within
   seconds. Now the hardware encoder is made again after a growing pause (0.3 s, 1 s, 2 s); the software one is used
   only when there is no hardware encoder or it has already worked; mirroring stops only after about ten losses in a
   minute. The encoder also gets evenly spaced timestamps instead of capture times (which jump by seconds on a still
   screen, the likely trigger of the losses), and the log line of a loss names the gap before it and the last
   setting change.

## 0.5.3 (2026-11-20): first public source release

1. **Open source** under GPL-3.0-or-later: `LICENSE`, `THIRD_PARTY.md` (every bundled library and filter list with
   its licence), SPDX headers, a public README. No change in what the apps do, except:
2. **Peter Lowe's ad and tracking server list is no longer shipped** in the APKs (its page states no licence for
   bundling). The apps download it with the weekly list update (the first time about a minute after the first start,
   on Wi-Fi) and compile without it until then. `lists.txt` marks such lists `download`; `PackagedListsTest` checks
   that they are not in the APK.
3. Build settings that differ per machine come from the environment (`TABCAST_TOOLCHAIN`, `TABCAST_DEBUG_KEYSTORE`,
   `TABCAST_KEYDIR`, `FDROID`) or a git-ignored `private/env.sh`; `scripts/scan-private.sh` checks the tree for
   private patterns.

## 0.5.2 (2026-11-19): Mirror screen survives a lost encoder; the first self-update of Tab Cast TV

1. **Mirror screen no longer takes the app down** (in 0.5.0 every attempt died 3-30 s
   in with `IllegalStateException: Invalid to call at Released state` from `dequeueOutputBuffer` in the once-a-second
   tick, uncaught on the "mirror" thread). The cause isn't in the logs (the media logs had rotated out; in three of the
   five crashes no video app was open, so "reclaimed by VLC/Brave" doesn't explain them all; the probe never ran the
   Exynos encoder longer than ~3 s). So:
   - The encoder runs in **async mode** (`MediaCodec.Callback` on the mirror thread): Android reports why a codec ends
     (`onError`: reclaimed for another app, no room on the chip, the component died, with its diagnostic code), and
     every codec call is guarded. Logged as `mirror: encoder lost: <codec> after N s and F frames (…, loss n): <why>;
     codec record: <Android's own metrics: error code, state>`.
   - **A lost encoder is made again** after 0.3 s, at the same level; three losses within a minute step down from the
     hardware encoder (960x720, 30 fps) to the software one (c2.android.vp8.encoder at 640x480, 15 fps, 1.2 Mbit/s;
     the TV restarts its picture at the new size). Projection, VirtualDisplay and sound carry on (`MirrorRecovery`).
   - **Nothing left:** mirroring stops cleanly with plain words on the tablet (toast + a notification that stays) and
     on the TV (12 s): "The tablet's video chip is busy with another app" (or "…video encoder keeps stopping").
     STATE `mirror=off` carries an optional `why` (an older TV ignores it).
   - An exception escaping the mirror thread now ends mirroring with a log line instead of killing the app.
   - The encoder log line says hardware/software and which settings stuck: `full` (CBR + real-time priority +
     latency), `realtime` (no CBR) or `minimal` (the Exynos refused "full" in probe 2; 0.5.2 tries without CBR before
     dropping the real-time priority).
2. **Tab Cast TV 0.5.2** is the first version installed by its own updater; it shows the
   tablet's "why" when mirroring ends.
3. Tests: `MirrorRecoveryTest` (5), `TvSmokeTest` (a size change mid-mirror; the stop note on the TV). Lint 0 issues.

## 0.5.1 (2026-11-18): Tab Cast TV updates itself; subtitle files for films; probe 2 fixes

1. **Tab Cast TV updates itself** (no Droid-ify needed any more). At start and once a day it reads its F-Droid repo's
   signed index (`link/RepoIndex.kt`: the jar's signer certificate must have the pinned fingerprint `8cf18bc2…47f0dd`,
   checked against the real index in `RepoIndexTest`). A newer version shows as **Update to x.y.z** on its start
   screen (D-pad), as a banner on the web remote and as **Update TV app to x.y.z** on the tablet's TV remote (CMD
   `update`: `install` | `check`; STATUS `update`, `updatestate`). Pressing it: what's new → download into the
   app's cache with progress → SHA-256 from the index → PackageInstaller session (`tv/SelfUpdate.kt`), no OK needed
   on Android 12+ with `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, else one OK in Android's dialog; Android checks the
   signer. First time: "Install unknown apps" for Tab Cast TV (the TV opens that page; the adb line if it has none).
   Plain errors ("No internet: …", "Download failed, try again", "Update cancelled: the app stays as it was");
   failed downloads are deleted and sessions abandoned. A film's position is saved before the app is replaced.
   "What's new" comes from `tools/fdroid/whatsnew/tv-<versionCode>.txt` (F-Droid changelogs).
2. **Subtitle files for films from the tablet** (they weren't played). Remote › **Subtitles… › Choose a
   subtitle file…** (system picker; .srt, .vtt, .ass, .ssa, also when the file has no proper type), remembered per
   film; a same-name file next to the film is still used when Tab Cast can read the folder. Any encoding (UTF-8 with
   or without BOM, UTF-16 with BOM, else Windows-1252 = Latin-1 + €…) is sent as UTF-8 (`link/Subtitles.kt`,
   `SubtitlesTest`). The TV fetches the file once into its own storage (so the film keeps its subtitles while the
   tablet sleeps), goes on from the same place when they arrive mid-film, and shows them larger, white with an
   outline on a dark box, ignoring the file's own font sizes. Logged on both sides (`file: subtitles …`,
   `film "…": subtitles from the tablet, N bytes`).
3. **Mirroring, from probe 2:** the C converter now writes only into a buffer of Tab Cast's own; Java copies it into
   the encoder's buffer with bounds checks (c2.android.vp8.encoder crashed the probe with SIGSEGV). Encoders get an
   explicit I420/NV12 input layout (not "flexible", whose buffer layout is undefined). When the tablet turns, the
   one VirtualDisplay is resized and gets a new ImageReader (Android 14 allows one per projection). Probe 2 itself:
   the same converter guard.
4. Tests: `RepoIndexTest` (5: signed index, other key, changed index, unsigned index, what's new), `SubtitlesTest`
   (5), `TvSmokeTest` (update keys in STATUS; subtitles arriving mid-film are fetched and kept). Lint 0 issues.

## 0.5.0 (2026-11-18): mirror the screen; help for pages that fail

1. **Mirror screen** (home, third big button): whatever the tablet shows and plays goes to the TV through Tab Cast TV.
   `MirrorService` (foreground, type mediaProjection): MediaProjection of the whole screen → VirtualDisplay →
   ImageReader RGBA fitted into 960×720 (the 4:3 screen fills it) → C/NEON conversion (`native/yuv.c`, now also in
   the tablet app as `libtcmirror.so`) → VP8 with `MirrorEncoder` (OMX.Exynos.VP8.Encoder, else c2.android.vp8.encoder;
   CBR 3 Mbit/s, key frame every 2 s and on request) → the link (`Wire.VIDEO`, newest kept, ≤6 queued; after a drop
   the sender waits for the next key frame). Sound: AudioPlaybackCapture (48 kHz stereo PCM, 20 ms per `Wire.AUDIO`).
2. **On the TV** (`TvMirror`): VP8 decoder onto a SurfaceView letterboxed in 16:9, AudioTrack (low-latency) at Tab
   Cast TV's own volume; the picture is shown when its sound comes out (A/V by the tablet's capture timestamps); more
   than ~0.3 s behind → it drops to the next key frame and asks for one (`Wire.KEYFRAME`); a still screen gets the
   last key frame and what followed sent again.
3. Light on the CPU: new images only when the screen changes, at most 30/s; a slow Wi-Fi (10+ dropped frames) halves
   the bitrate once. Screen kept on while mirroring with the backlight at its minimum through a 1-pixel overlay
   (needs "display over other apps", asked once; else a dim wake lock keeps it on as it is). The power button, Stop
   (notification, remote) or Back on the TV end it cleanly. DRM video shows black (said in the start dialog).
4. **Pages that fail** (phase 3): the Cast list offers **Mirror this instead**; the TV remote has **This didn't
   work**: the TV sends its state, caught list and log to the tablet, which saves them with its own log in
   `Android/data/dk.pennico.tabcast/files/reports/<time>/` (one `adb pull`). Pop-ups and new windows
   stay refused on the TV (since 0.2).
5. Link (backward-compatible): HELLO_ACK `mirror=1`; uses the reserved `VIDEO_CONFIG/VIDEO/AUDIO_CONFIG/AUDIO/KEYFRAME`
   messages; `STATE mirror=off`; STATUS mode `mirror`; CMD `report` → `REPORT` (110). An older TV: the tablet asks to update it.
6. Build: the tablet app now builds native code (ndk-build), so AGP strips native libs; youtubedl-android's `*.zip.so`
   are kept as they are (`keepDebugSymbols`).
7. Tests: `TvSmokeTest.mirrorView` (start, frames, volume, end from either side), `ScreensSmokeTest` opens the mirror
   screen; lint 0 issues. The encoder/decoder path itself needs the devices (probe 2 and a device test).

## 0.4.0 (2026-11-18): films from the tablet; the TV keeps them

1. **Cast a file.** A video on the tablet plays on the TV as it is (MKV/MP4/WebM…, H.264/HEVC/VP9/AV1 as the TV
   decodes them; no transcoding): Tab Cast → **Cast a file** (the tablet's videos, newest first, or "Choose another
   file…"), or **Share / Open with → Cast to TV** from VLC, Files, Gallery (new share target for videos,
   `FileShareActivity`). The tablet serves the file over HTTP with Range requests at a random path only
   (`link/FileServer`); the share permission can end with the share screen, so the file descriptor is opened at once
   and kept for the cast.
2. **Rolling cache on the TV** (`link/FilmCache`, pure JVM, tested over real HTTP): Tab Cast TV copies the film into
   4 MB chunks on its disk, as fast as the download limit allows (default 20 Mbit/s, Settings › Advanced; the router
   hung under full load), into what it may use: its free space minus 1 GB. Order: the chunk the player reads, the
   container's first and last chunk, forward to the end, then what lies before. Full: it evicts what is furthest
   behind the play position (96 MB kept for rewinds), then what is furthest ahead. A film that fits ends up entirely
   on the TV. The player reads only from the cache (`FilmDataSource`): a missing piece makes it wait, never fail.
   The cache of a film is deleted when it ends or the next one starts; the TV remembers the position per film.
3. **The tablet can sleep.** Tablet asleep or gone: the TV plays on from the cache; at the end of what it holds it
   pauses with "Waiting for the tablet…" and goes on by itself when the tablet answers (retries 1 s … 15 s,
   forever). The tablet keeps its wake + Wi-Fi lock only while the TV still needs bytes ("the whole film is on the
   TV" → locks off, log `cast service: wake + Wi-Fi lock off`). If the tablet app was restarted meanwhile, it serves
   the same file again when it sees the TV still playing it, and the TV switches to the new address without stopping.
4. **Remote for films** (same screen as the TV browser's): play/pause, seek, ±10/30 s, volume, **Sound…** and
   **Subtitles…** (embedded tracks; a sidecar `.srt/.vtt/.ass` with the film's name when Android lets Tab Cast see
   it), Stop, and in plain words how long the tablet is still needed ("On the TV up to 1:12:00: the tablet can sleep
   for about 40 min" / "The whole film is on the TV"). The notification and the iPhone's web remote say the same.
   A film whose sound the TV can't decode (DTS…) says so.
5. **Light UI review:** the start page opens with big **Cast a page / Cast a file** buttons; Settings keeps the
   everyday items on top and folds the technical ones (TV picture limits, relay, browser, yt-dlp, site rules, file
   download limit) under **Advanced settings**; the TV's waiting screen and the notification lose protocol names.
6. Link (one version backward-compatible): new message `FILE` (20), CMD `audio`/`subs`, STATUS `kind=file`,
   `fileid`, `heldto`, `held`, `complete`, `waiting`, `free`, `cache`, `atracks`/`atrack`, `stracks`/`strack`,
   `nosound`; HELLO_ACK `files=1`, `free`. A 0.3.3 TV doesn't say `files=1`: the tablet asks to update it.
7. Probe 2 (separate debug app 0.2.0-probe2, `tools/run-probe2.sh`): VP8 encoders at
   960×720/1280×720, other apps' sound capture, mirror → VP8 pipeline, a long dimmed run, the PROJECT_MEDIA appop.
8. Tests: `FilmCacheTest` (ranges, whole film, restart keeps chunks, bigger than the budget, tablet asleep → waits →
   resumes, rate cap, jump ahead), `TvSmokeTest.filmFromTheTablet`, `TvRemoteTouchTest.filmLandscape` (Tab S2 size).

## 0.3.3 (2026-11-15): controls keep working in the background; media controls for every cast; F-Droid

1. **Media controls for every cast.** A page opened on Tab Cast TV (Share → Open on TV, or ⋮ → "Open this page on
   the TV" in the in-app browser) had no notification and no lock-screen controls: only FCast/Chromecast casts
   started the media service. Now the same foreground service (type mediaPlayback, wake + Wi-Fi lock) and
   MediaSession serve both: title, play/pause, −10/+30 s, seek, stop, volume keys → TV volume. It also starts when
   the TV remote screen sees a page open on the TV (e.g. opened from the iPhone). It ends with Stop, or 5 s after
   the TV has nothing open.
2. **Tab Cast TV link kept up during a session.** When the link drops (Wi-Fi power save, the TV app restarted…) the
   tablet reconnects by itself (1 s, 2 s, 4 s … 15 s). Playback commands from the notification, lock screen and
   remote now carry an id and the TV answers `ACK`; a command sent on a dead link, or not answered within 4 s,
   waits (notification: "reconnecting…" / "sending…"), the link is rebuilt and the command is sent again (up to
   30 s old). The commands are idempotent (play, pause, absolute seek, absolute volume), so a resend never toggles
   twice. A 0.3.2 TV (no ACK) still works, without the resend.
3. **FCast / Chromecast:** a command is never a silent no-op any more. If the connection is gone (or still
   reconnecting after 5 s), it reconnects to the TV first, then sends; a failed command reconnects and retries once.
   A keep-alive check every 10 s reconnects a lost connection during a cast before the next button press needs it.
   Events from a replaced connection are ignored (they could mark the new one as disconnected).
4. **Battery:** at the first cast, Tab Cast asks once to run in the background (battery optimisation off). With it
   on, Android may refuse the media notification for a cast that starts in the background (Share → yt-dlp) and
   pause the app while the screen is off. The refusal is now logged with that hint.
5. **Logging** for the next tablet log: `media session: …` / `cast service started|stopped`, `TV session start|end`,
   `TV link closed …; reconnecting`, `TV link: reconnected after N tries`, `TV command <c> #id sent|done (ms)|no
   answer…`, `TV command <c> sent (ms)` (FCast/Chromecast), `keep-alive: …`, `media control: …`.
6. **F-Droid:** release signing (key from a secret store, never in git); `tools/publish-fdroid.sh` builds and tests
   the pair and publishes **Tab Cast TV only** to the private F-Droid repo `pennico/tab-cast-fdroid` (GitHub Pages;
   Droid-ify on the TV). The tablet app stays on USB (GPL-3.0 youtubedl-android inside). Public strings no longer
   name the Wi-Fi network or a LAN address.
7. Tests: `TvLinkSessionTest` (ACK; link cut → reconnect → command delivered; no ACK → reconnect → resend; a newer
   play/pause replaces a waiting one); `TvRemoteTouchTest` expects PAUSE/SEEK instead of TOGGLE/SEEK_BY.

## 0.3.2 (2026-11-14): simpler on the iPhone

1. **Start view in the web remote**, shown when nothing is open on the TV (and under "Open something else"
   otherwise):
   - your sites as tiles: the tablet's start-page sites (sent over the link when it connects) plus any added with
     "Add the TV's page to your sites"
   - the last 12 pages opened on the TV
   - the four test pages (HLS demo, archive.org MP4, PeerTube, TED)
   One tap opens a page on the TV.
2. **"Open copied link"**, a big button at the top:
   - Where the browser can read the clipboard (https/localhost), it opens the copied link at once.
   - On the TV's plain-http page, Safari doesn't offer that. The button focuses the box, and pasting a link there
     opens it on the TV right away. A link inside shared text is picked out.
3. **One-step pairing:** an unpaired device asks the TV for a code by itself and the code box is focused. Six digits
   pair at once. The rate limits stay.
4. **More:** the Shortcut and the bookmarklet moved under "More", out of the main steps. WEB-REMOTE.md starts with 5
   short iPhone steps.

## 0.3.1 (2026-11-14): ad blocking actually loads

1. **Cause:** 0.2.2–0.3.0 shipped the filter lists as `filters/<name>.txt.gz` assets. The APK build decompressed
   them and dropped the suffix, so the app opened files that weren't there (`FileNotFoundException:
   filters/easylist.txt.gz`). **Nothing was blocked on the devices.** The tests read the source tree, so they passed.
2. **Fix:**
   - The lists ship as plain `filters/<name>.txt`; the APK's zip deflates them, so the APK size is about the same.
   - One loader (`FilterLists`) serves the apps, the source-tree tests and the new packaged-APK test.
   - The weekly downloads still keep their own gzipped copies in `files/filters/`.
3. **`PackagedListsTest`** (tablet and TV modules) opens the APK Gradle just built and loads every list from its
   assets with the app's loader: 112,911 network rules and 24,550 hiding rules in both APKs, and doubleclick is
   blocked.
4. **Visible state:**
   - The log says `ad blocking active: N network rules, M hiding rules …` on start, or
     `ad blocking NOT active: …`.
   - The status carries `adsready`; the tablet remote and the web remote show "lists not loaded!" when it's false.

## 0.3.0 (2026-11-14): web remote + pairing for the iPhone and the Mac

1. **Pairing everywhere:** Tab Cast TV obeys only paired devices, the tablet too (it pairs once after updating).
   - The TV shows a 6-digit code, valid for 2 minutes and 5 tries; after 5 wrong tries pairing is locked for a minute.
   - The device gets a 256-bit random token. The TV stores only its SHA-256.
   - "Paired devices" on the TV's waiting screen (and in the web remote) removes one.
   - An unpaired device can't push the paired tablet off the link.
2. **Web remote** at `http://<TV>:46897`, mobile-first, light/dark, Add to Home Screen. It does what the tablet's
   remote does:
   - open an address; the live picture with tap/drag/hold; Type…
   - ⏸/▶, −10/+30 s, seek, volume
   - videos on the page, Play full screen / Page's own player, Back, Reload, Close page
   - ad blocking for the site or all sites, and the banners
3. **Open on TV from other apps:**
   - `POST /api/open` with the `X-TabCast-Token` header
   - an Apple Shortcut "Open on TV" for the Share menu on iPhone and Mac (`tools/make-shortcut.py`; it asks for the TV
     address and token at import, the file holds no secret; sign it on the Mac)
   - a bookmarklet that opens a one-tap "Open … on the TV?" page
   - separate, removable tokens for Shortcuts
4. **Security:** the cookie alone doesn't authorize a POST without the `X-Requested-With: tabcast` header, so no
   CSRF. Only http(s) addresses are opened.

## 0.2.2 (2026-11-14): Brave-level ad and tracker blocking in both apps

1. **Filter lists:** the lists Brave and uBlock Origin use: EasyList, EasyPrivacy, uBlock filters, uBlock filters –
   Privacy, Peter Lowe's list. They ship in the APKs (work offline) and update weekly on Wi-Fi. List versions, engine
   size and load time go into the log.
2. **Own compact engine** (`shared/core/adblock`), instead of the 115-host list of 0.1/0.2:
   - Network rules: host rules, patterns, exceptions, `$important`, types, first/third party, `$domain`, `$badfilter`,
     page-level `$document`/`$generichide` exceptions.
   - Navigation to known ad/malware pages (`$document` rules) is stopped.
   - Element hiding: site rules, plus generic rules for just the classes/ids each page has.
   - Rules it can't apply faithfully are skipped and counted, never half-applied: regex, `$csp`, `$removeparam`,
     `$redirect-rule`, scriptlets, procedural selectors.
3. **Levels**, each app with its own setting:
   - **Off**
   - **Standard** (default): cross-site ads and trackers, like Brave's default
   - **Aggressive**: also the site's own ads, plus generic element hiding
4. **Per-site exceptions:**
   - TV, from the tablet's remote: "Ad blocking on the TV…" sets this site's level or the level for all sites, and
     the page reloads. When a page's video doesn't start and requests were blocked, the remote offers "Turn ad
     blocking off for this site".
   - Tablet: ⋮ → Ad blocking on this site…; Settings → Ad and tracker blocking.
5. **Counts:** blocked requests per page are logged (`ad blocking: N of M requests blocked on host (level)`, TV:
   `page loaded in X s: …`) and shown on the TV remote.
6. **No stutter:** the weekly recompile waits while Tab Cast TV's player plays.
7. **Attribution:** in the tablet's Settings and on the TV's waiting screen.

## 0.2.1 (2026-11-14): fixes from the first TV-browser test

1. **TV remote in landscape:** the controls ended up under the tablet's navigation bar. The picture took the full
   width at 16:9 (558 dp of the 768 dp screen). Landscape is now two panes: info and picture on the left (as large as
   fits), controls on the right, nothing below the edge. Drags on the picture always go to the TV page. A Robolectric
   test taps every control through the real touch dispatch at the Tab S2's size, in both orientations.
2. **Poster over the video:** when the TV switched to its own player, the page's video layer (a poster or a paused
   frame) could stay on top: two media layers with no defined order. The page is now hidden while the TV's player
   plays, the player's video sits above other media layers, artwork is off, a spinner shows while it buffers, and the
   first frame is logged.
3. **Volume −/+:** they did nothing because the Chromecast's HDMI volume is fixed for apps. Tab Cast TV now uses the
   media volume where an app can move it, else its own level (the player and the page's media, 10 % steps). Every
   change is logged; the remote shows the level. The tablet's volume keys control the TV while the remote is open.
4. After Share → Open on TV: a hint to pause the video in the other app (Brave keeps playing in the background).

## 0.2.0 (2026-11-14): Tab Cast TV, a browser on the TV (with the tablet app 0.2.0 as a pair)

Decision: the TV gets its own browser first; mirroring comes after.

1. **Tab Cast TV** (`tv/`, `dk.pennico.tabcast.tv`): an Android TV app with its own WebView and the tablet's catching
   code (inject.js in every frame, the request hook, the ad blocklist). It blocks pop-up windows and stops page jumps
   to another site without a click (the tablet can still open the blocked page).
2. **Open on TV.** On the tablet, Share → **Open on TV**, or ⋮ → **Open this page on the TV**. The page opens on the
   TV.
3. **Full screen by itself.** When the page's video plays (and isn't a short preview), the TV plays it in its own
   player (Media3), full screen, with the TV WebView's cookies, user agent and Referer. If that player fails, the
   page's own player is stretched over the screen instead.
4. **TV browser remote on the tablet:**
   - a live picture of the TV page: tap = click on the TV, drag = scroll, hold = long tap
   - play/pause, seek, ±10/30 s, TV volume
   - the videos the TV found
   - Back, Reload, Type…, Close
   - "Open anyway" for a blocked jump
5. **"Open on the TV with my login"** (optional): sends the tablet's cookies for that one site along with the link.
6. Under the hood:
   - `:shared` holds the catching code, its tests and the page assets, used by both apps.
   - `:link` is the tablet ↔ TV connection: TCP 46898, a handshake that ignores port scans, latest-only picture
     queues, ping. Mirroring will use the same link.
   - inject.js takes player commands in every frame (play, toggle, seek, maximize) and reports the playing video's
     position.

## Unreleased: 0.2 "Cast this tab" (mirror the page to the TV), paused for the TV browser

- Step 1, probe: `probe/` (separate debug app `dk.pennico.tabcast.probe` 0.2.0-probe1) measures PixelCopy, C colour
  conversion, ByteBuffer encoders, VirtualDisplay paths and MediaProjection + playback audio capture on the tablet;
  `tools/run-probe.sh` runs it from the Mac. Shared C code in `native/` (RGBA → NV12/I420, BT.709, NEON).

## 0.1.1 (2026-11-14): fixes from the first tablet tests

1. TV "Test" button: Google's sample video answers 403 now; the button checks a list (archive.org MP4 ×2, Mux HLS)
   from the tablet and casts the first that answers.
2. Share while something plays (or while the dialog is open) always handles the new link (the share dialog is
   `singleInstance` with `onNewIntent`; the Remote opens in the app's own task).
3. YouTube via yt-dlp: tries the `visionos` client first (no player script, no JavaScript challenge in QuickJS);
   live steps in the Share dialog, Cast button and Cast list; a timeline of each run in the log; time limits.
4. Frozen picture on YouTube 4K: HLS masters are trimmed to what the TV decodes (default ≤1080p, H.264, ≤60 fps;
   Settings → TV picture); quality shown on the Remote.
5. Page videos didn't start in Tab Cast: pages may now start their own video (WebView no longer requires a tap for
   every play; setting). Refused plays and video errors are logged.
6. New start page: your sites as tiles (add, rename, move, remove), recently cast with "Cast again", test pages
   folded away, TV status; light/dark with the app.
7. Crash on every site with a service worker (YouTube, many others): fixed; the request hook never touches the
   WebView, and a failing hook lets the request through.
8. Share on a site yt-dlp doesn't know: opens the page in the browser within seconds (no 35 s generic extractor).
9. Browser mode on YouTube/Vimeo video pages: yt-dlp starts by itself, shows progress, logs found/failed/timeout.
10. Stop always works: the notification's Stop ends the service and notification at once and stops the TV on its own
    thread (4 s limit); a cast still on its way can't restart the TV; after the app was killed while casting, Tab
    Cast offers to stop what is still playing. If Android kills the page renderer (low memory), the browser reopens
    the page instead of the app dying. A watchdog logs where the main thread hangs.
11. Cast list: when nothing is playing on the page, the first stream is no longer called "Best match" (it may be an
    ad or another video).

## 0.1.0 (2026-11-14)

First build: catching browser, Share target with yt-dlp, FCast/Chromecast casting, relay, remote, site rules.
