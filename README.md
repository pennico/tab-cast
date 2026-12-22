# Tab Cast

Cast the video of any web page from an Android tablet to the TV, **without Google Play Services** on the tablet.
Two apps that work together:

- **Tab Cast** (tablet/phone, `dk.pennico.tabcast`): a small browser that finds the stream a page plays and sends it
  to an FCast receiver or a Chromecast; also casts files from the tablet, and mirrors the whole screen as a fallback.
- **Tab Cast TV** (Android TV, `dk.pennico.tabcast.tv`): a browser on the TV that the tablet (or a phone's web
  remote) opens pages in; it plays their video full screen with Media3, keeps films from the tablet in a rolling
  cache, shows the mirrored screen, and updates itself from its F-Droid repo.

**Tab Cast for Mac** (menu bar app, macOS 13+) sends a window, the screen or a second screen of a Mac to Tab Cast
TV, and since 0.7.0 also plays to a **Chromecast without Google TV** (a window or the screen, files and web links): see
"Tab Cast for Mac and Chromecasts without Google TV". From 0.7.1 it updates itself from this repository's releases
(TV icon › Check for Updates…, and once a day).

Open a page in Tab Cast, start the video, tap **Cast**. Or, in any browser, **Share → Cast to TV**. Videos on the
tablet: **Cast a file**, or Share → Cast to TV from VLC, Files, Gallery. Anything else: **Mirror screen**.

Developed on a Samsung Galaxy Tab S2 (LineageOS 21, Android 14, 32-bit ARM, no Google apps) and a Chromecast HD
(Android TV 14) with FUTO's FCast Receiver. Licence: GPL-3.0-or-later (see `LICENSE` and `THIRD_PARTY.md`).

## Limits (stated, not fought)

- **No DRM.** Widevine/PlayReady/FairPlay streams (Netflix, Prime Video and other subscription services) are
  encrypted for the device that plays them; no casting app can hand them to the TV. Use the TV's own apps. Tab Cast
  marks such streams "DRM (won't play)".
- **No Google Play Services.** Tab Cast talks to receivers directly (FCast protocol, and the Cast protocol's Default
  Media Receiver through the FCast SDK); it doesn't use the Google Cast SDK, so no Google-only receiver apps.
- Players that don't load a manifest or file at all (YouTube's own player, Vimeo's web player): there yt-dlp is the
  route (built-in site rules send these pages to yt-dlp).
- URLs signed for one client fingerprint, live WebRTC players, P2P-only players: rare; the Cast list shows them
  failing ("HTTP 403"), and the relay (long-press → "Cast through the tablet") is the next thing to try.
- The tablet APK is built for **armeabi-v7a** only (the reference tablet); see "Build" to change `abiFilters`.

## Install

**Tab Cast TV** (on the TV): add the F-Droid repo **https://pennico.github.io/tab-cast-fdroid/repo** in an F-Droid
client (F-Droid, Droid-ify) and install Tab Cast TV from there, or install the APK by USB:

```sh
adb install --no-streaming -r tab-cast-tv-<version>.apk
```

From 0.5.1 Tab Cast TV updates itself from that repo (see below). One-time setup on the TV for that: "Install unknown
apps" for Tab Cast TV (the TV offers the settings page; by USB:
`adb shell appops set dk.pennico.tabcast.tv REQUEST_INSTALL_PACKAGES allow`).

**Tab Cast** (on the tablet): the APK from the GitHub release, by USB (or open it on the tablet). From 0.5.4.1 it
updates itself from the same repo (Settings › Updates; Android asks once to allow "Install unknown apps" for Tab Cast,
or by USB: `adb shell appops set dk.pennico.tabcast REQUEST_INSTALL_PACKAGES allow`):

```sh
adb install --no-streaming -r tab-cast-<version>.apk
```

(`--no-streaming`: streamed installs fail on some tablets with "splice failed: EINVAL".) A release has one
`SHA256SUMS` for its APKs: `sha256sum -c --ignore-missing SHA256SUMS`. **Pairing:** the first time the tablet opens
a page on the TV, Tab Cast TV shows a 6-digit code; type it on the tablet once.

The TV, the tablet and any phone using the web remote must be on the same Wi-Fi, and that network should be one you
trust: see "Network and privacy".

**After any uninstall of the tablet app** (also when moving from a debug to a release build) Android forgets the adb
grants below. Apply again the ones you use (Mirror screen: no capture dialog, the dimming overlay; films: same-name
subtitle files next to the film):

```sh
adb shell appops set dk.pennico.tabcast PROJECT_MEDIA allow
adb shell appops set dk.pennico.tabcast SYSTEM_ALERT_WINDOW allow
adb shell appops set --uid dk.pennico.tabcast MANAGE_EXTERNAL_STORAGE allow
```

Undo: the same lines with `default` instead of `allow`.

## How it works

1. **Catching (any site, no list).** Tab Cast is a small browser on the system WebView. A script injected at document
   start into every frame (`shared/src/main/assets/inject.js`) and the WebView's request hook
   (`shouldInterceptRequest`) watch what the page actually plays:
   - HLS (`.m3u8`) and DASH (`.mpd`) manifests, found by URL, by `Content-Type`, or by sniffing fetch/XHR responses.
     This finds the stream behind players that play `blob:` URLs through MediaSource (hls.js, Shaka, dash.js,
     video.js…), also inside cross-origin iframes (embedded players);
   - `<video>`/`<source>` files (MP4, WebM…), and which video is really **playing** (duration, size);
   - `og:video` / JSON-LD metadata and embedded player URLs.

   The Cast list ranks what was caught (`core/Catch.kt`): the master playlist of the playing video first, then DASH,
   then files; ad hosts, segments, dead links (it test-fetches the top few, `core/Http.kt` Prober) and DRM streams go
   down. It shows quality, length and size.
2. **yt-dlp** (`ytdlp/YtDlp.kt`, youtubedl-android: Python + yt-dlp, armeabi-v7a) for sites whose player doesn't load
   a castable stream (YouTube, Vimeo): the Share target tries it first (for sites without a rule with yt-dlp's generic
   extractor off, so an unknown site goes to the browser in seconds instead of half a minute); in the browser it
   starts by itself on video pages of yt-dlp sites (`ytdlpAuto`) and is the "Find with yt-dlp" button, also for each
   embedded player on the page. Its steps show live (Share dialog, Cast button, Cast list) and each run logs a
   timeline (`yt-dlp steps: 0.0 s start · …`) and its outcome; runs time out (60 s quick try, 150 s full run).
   **YouTube speed:** the default clients need YouTube's 2.6 MB player script and its JavaScript challenge, which took
   most of a minute on the reference tablet, every time. The `visionos` client returns the same HLS master without
   any of it, so the YouTube rule tries it first (`ytdlpTryFirst`) and falls back to the default clients if it fails
   (age check, signed-in cookies). `core/YtDlpPicker.kt` picks what the TV can play: HLS master > DASH > file with
   sound and picture (YouTube's separate video-only/audio-only files are skipped). yt-dlp updates itself weekly
   (Settings); an update is used only if the file comes from yt-dlp's own GitHub release, has the size the release
   lists and matches the release's `SHA2-256SUMS` (`ytdlp/YtDlpUpdate.kt`), otherwise the yt-dlp in use stays.
3. **Site rules** (JSON) for what neither of the two handles; see below.
4. **Sending.** FUTO's FCast sender SDK (MIT, the library Grayjay uses; Rust core) speaks both:
   - **FCast Receiver** on the TV (default, recommended): the TV gets the stream URL **plus the page's headers and
     cookies** (Referer, Origin, User-Agent, Accept-Language, Cookie) and its ExoPlayer sends them with every request,
     so protected streams play without the tablet in the middle.
   - **Chromecast built-in** (Default Media Receiver `CC1AD845`): it can't take headers and needs CORS for HLS/DASH,
     so by default the stream goes **through the tablet**: `core/RelayServer.kt` fetches with the page's headers and
     fresh WebView cookies, adds CORS, and rewrites manifests so segments and keys also go through it. It is not an open
     proxy: only random per-cast session paths are served, and a session fetches only its own cast (the stream, the
     page, the hosts the cast's own playlists name, and same-site redirects of those). Anything else gets 403 before
     any request, and so do addresses on the local network unless the stream itself is on it. The browser's cookies
     go only to the cast's own hosts, and so do the page's Authorization and token headers. A session ends after 2 h
     without requests (`RelaySessionTest`).
5. **What the TV can decode** (`core/HlsFilter.kt`): before an HLS master goes to the TV, the tablet reads it and
   leaves out variants above Settings → TV picture (default ≤1080p, H.264 only, ≤60 fps; the limit is on the short side,
   so a portrait 1080x1920 video keeps 1080p, and the long side may be at most 16/9 of it). YouTube offers up to
   2160p60 VP9 at 28 Mbit/s; the Chromecast HD's receiver switched up to one it couldn't decode and the picture froze
   while the sound went on. When something is left out, only the filtered master is served by the tablet (relay
   session in "playlist only" mode); the TV fetches everything else itself. If the TV hasn't fetched it within 12 s
   (can't reach the tablet), the original playlist is sent instead.
6. **Remote**: play/pause, seek, ±10/30 s, TV volume (also with the tablet's volume keys), stop. A foreground service
   (mediaPlayback, wake + Wi-Fi lock) keeps the connection and the relay alive with the screen off (with battery
   optimisation on, only until Android's Doze: see "Battery optimisation and Doze") and owns the media notification +
   lock-screen controls for **every** cast, also pages open on Tab Cast TV. The Wi-Fi lock's high-performance mode is
   documented as having no effect from Android 14; the log says which mode and Android version it ran with, and it
   goes once that is confirmed on a tablet. A TV that can't be reached doesn't hold the tablet: the locks go after 10
   min (back when the TV answers), reconnects slow down to minutes, and the cast ends after 2 h when the TV refuses
   the connection (Tab Cast TV not running) or 6 h otherwise, with a notification. This holds for FCast and Chromecast
   casts too. A command finding the connection lost reconnects first; a keep-alive reconnects during a cast. **Stop
   always works**: it ends the app side at once (state, relay, service, notification) and tells the TV on its own
   thread (4 s limit, then the connection is dropped); a cast still on its way can't restart the TV afterwards. If the
   app was killed while casting, the next start (or the notification's Stop) offers to stop what is still playing.
7. **Start page**: your sites as a striped list (⋯ to rename/move/remove; "+ Add to start page" in the bottom bar),
   recent casts with "Cast again", public test pages folded away; `core/StartPage.kt`, screenshots with
   `jstest/shot.mjs`.
8. **The look (0.6)**: one set of colours and drawables for both apps in `shared/…/look/Look.kt` (grey bars, round
   glossy transport buttons, the green-grey LCD, a sidebar, striped lists, blue selection; drawn in code, no images).
   The tablet's main window is toolbar (transport, LCD, TV volume) + sidebar (Cast · TVs · More) + the page + bottom
   bar (`ui/BrowserActivity.kt`, `ui/LookViews.kt`); the TV's start screen is `tv/TvHome.kt`. `LookShotsTest` and
   `TvHomeTest` draw them to `app|tv/build/look-shots/*.png` (Robolectric native graphics).

Robustness on a 2 GB tablet: the request hook never touches the WebView (it runs on Chromium's network threads,
also for service workers); if Android ends the page's renderer for memory, the browser reopens the page once instead of
the whole app dying (after a renderer crash, or a second loss within a minute, it shows "The page closed the browser"
with Reload instead of a reload loop); the page is paused while Tab Cast is in the background (not during full-screen
video); a watchdog logs where the main thread is when it hangs for 5 s.

Links to other apps (store, maps, `intent:` links) open only from the main page, after your tap (or a redirect that tap
started, within 5 s), and only after "Open in <app>?"; never into Tab Cast itself. Addresses other apps hand to the
browser must be web addresses. Share → Cast to TV casts a shared link at once; a video link *opened* with Tab Cast
from another app asks "Cast this video to the TV?" first. `file:` links aren't taken (apps send `content:` links).

The TV is found by mDNS and by **scanning the Wi-Fi /24 for ports 46899 (FCast) and 8009 (Cast)**, because mDNS is
unreliable on some networks; it is remembered by IP. If the IP changes (DHCP), a cast re-scans: a device with the
saved TV's name is taken; any other is offered with "Your TV wasn't found at its address … use it?", and No keeps the
saved TV. The first-run scan saves a TV without asking only when exactly one answered. Everything runs on the tablet
and the TV; there is no server.

### Why Kotlin and not C

This app is Android UI + the system WebView + Android networking/media-session APIs, which have no practical C (NDK)
API; the casting SDK and the yt-dlp wrapper are JVM libraries. So Kotlin. The one C part is the per-frame RGBA → YUV
conversion for the mirroring encoder (`native/yuv.c`, NEON on ARM), pure computation on every pixel at 30 fps.

## Tab Cast TV: the browser on the TV (0.2.0)

`tv/` is a browser with the same catching code as the tablet (`:shared`); the tablet opens pages in it and is its
remote, over `:link` (TCP, the TV listens on 46898; the tablet finds it at the saved TV's IP).

- **Opening a page:** Share → **Open on TV**, or ⋮ → **Open this page on the TV** (or **…with my login**, which
  sends the tablet's cookies for that site; on the TV they expire after 30 days). **Forget logins on this TV** (on
  its start screen, or in the web remote's This TV card) signs the TV's browser out of every site: cookies, stored
  site data, form data and HTTP logins.
- **Playing:** when the page's video plays, the TV switches to Media3's player, full screen. The TV loaded the page,
  so its own cookies, user agent and Referer go with the requests and no relay is needed. If that player fails, the
  page's own player is stretched over the screen (inject.js `maximize`, no gesture needed). If Android ends the TV
  browser's renderer during a video, film or mirrored screen, a new browser view takes its place and the picture
  goes on; Back reloads the lost page.
- **Screen:** kept on only while a page, video, film or mirrored screen shows, so on the start screen the TV's
  screensaver or sleep starts after its own timeout. The link and the web remote stay open meanwhile: a cast wakes
  the screen (a 5 s wake lock) and brings Tab Cast TV to the front. If Android doesn't let it come to the front, the
  tablet says "Tab Cast TV isn't open on the TV: open it there, then cast again".
- **Remote (TvRemoteActivity):**
  - a live picture of the TV page (JPEG, 3/s): tap, drag and hold are forwarded as touches
  - player controls (native player, or inject.js commands to the frame that plays)
  - TV volume (Android media volume)
  - the list of caught videos
  - Back / Reload / Type / Close
- **Pop-ups:** new windows are refused. A page that tries to jump to another site without a click is stopped; the
  remote offers "Open anyway".
- **Log:** `adb pull /sdcard/Android/data/dk.pennico.tabcast.tv/files/tabcast-tv.log` or `adb logcat -s TabCastTV`.
  Web addresses in it always lose their query string and fragment (`?…`).

**Keeping control (0.3.3):** while a page is open on the TV, the tablet keeps the link up (reconnects 1 s … 15 s
backoff, slowing to 1 … 5 min once the TV has been unreachable for 10 min) and shows the media notification. Playback
commands carry an id and Tab Cast TV answers `ACK`; one sent on a dead link or unanswered for 4 s waits, the link is
rebuilt and it is sent again (≤ 30 s old). Commands are idempotent (play/pause/absolute seek/volume).
`TvLinkSessionTest` covers it. With nothing open on the TV, no remote and no mirroring, the link closes after 60 s
unused and is made again when needed (`TvLinkIdleTest`).

## Films from the tablet (0.4.0)

**The TV plays; the tablet only starts it.** Cast a file (or Share → Cast to TV from VLC/Files/Gallery) serves the
video as it is from the tablet (`link/FileServer.kt`: GET/HEAD with Range, random per-cast path, nothing else
reachable). Tab Cast TV copies it into a **rolling cache** on its disk (`link/FilmCache.kt`) and its player reads
only from there (`tv/FilmSource.kt`), so the tablet can sleep once the TV holds enough:

- chunks of 4 MB in `files/films/<id>/` on the TV; budget = what it holds + free space − a margin (a quarter of that,
  at least 256 MB); with no room left the TV shows "The TV has only N MB free: free some space on the TV", and the
  tablet's remote and notification say the same; download limit (default 20 Mbit/s, some home routers hang under full
  load) in the tablet's Settings › Advanced, sent with each film
- fetch order: the chunk being read, the first chunk and the last two (container header and index, never evicted),
  forward to the end, then what lies before; full → evict furthest behind (96 MB kept for rewinds), then furthest
  ahead
- tablet unreachable → retry 1 s … 15 s forever; the player waits at the edge ("Waiting for the tablet…") and goes on
  by itself; a player error re-prepares where it was (after 3, 6, 12, then 24 s; the count starts over once the film
  has played 10 s past the last error)
- one film cached at a time: the next one deletes the previous; the end deletes it; the position is kept per film
  (`TvFilms.kt`, resumes from there unless in the first 30 s or the last minute)
- tablet: foreground service with wake + Wi-Fi lock only while the TV still needs bytes (`CastService.holdLocks`);
  the TV pulls, so a film keeps coming in Doze as well;
  a restarted tablet app serves the same file again when the TV still plays it (`FileCast.resumeIfNeeded`), the TV
  just switches address
- tracks: Media3 lists audio/subtitle tracks; unsupported ones (DTS on the Chromecast HD) are marked, and a film with
  no playable sound says so
- subtitles (0.5.1): remote › Subtitles… › **Choose a subtitle file…** (remembered per film), or a same-name file next
  to the film (`Film.srt`, `Film.en.srt`, …), found only when Android lets Tab Cast list the film's folder (optional
  `adb shell appops set --uid dk.pennico.tabcast MANAGE_EXTERNAL_STORAGE allow`, undo `… MANAGE_EXTERNAL_STORAGE
  default`). Read in any common encoding and sent as UTF-8 (`link/Subtitles.kt`); the TV keeps its own copy (the
  tablet may sleep) and shows them large on a dark box. A subtitle file chosen during a film doesn't restart it
  (position, pause and sound track are kept). Subtitle files (0.5.4): SubRip `.srt` (also with '.' before the
  milliseconds or without cue numbers), WebVTT `.vtt`, SSA/ASS, TTML/DFXP, and, converted to SubRip on the tablet,
  MicroDVD and SubViewer (`.sub`; MicroDVD without a frame rate in the file is read at 23.976 fps), YouTube `.sbv`,
  SAMI `.smi` (first language) and MPL2. Picture subtitles (VobSub `.idx`/`.sub`, PGS `.sup`) can't be sent as files.
  Subtitles inside the film (0.5.4: Media3 1.9): SubRip, SSA/ASS, WebVTT, TTML, DVD VobSub, Blu-ray PGS and DVB. A
  track the TV still can't use (a sound format it lacks, such as DTS on the reference TV, or a subtitle format Media3
  doesn't read) is marked "can't play here" and greyed out in Subtitles…/Sound… on the tablet and the web remote (on
  the tablet a tap explains it and points to "Choose a subtitle file"), and the TV refuses it anyway. A subtitle track
  that fails while playing is turned off while the film goes on. For such a film, use a subtitle file.

## Mirror screen (0.5.0)

The fallback for whatever has no castable source (a page that fails, an app): the tablet's whole screen and sound on
the TV. It is the one mode that needs the tablet awake. Sender `app/.../mirror/` (`MirrorService`, `MirrorEncoder`,
JNI `app/src/main/jni/mirror_jni.c` + `native/yuv.c`), receiver `tv/.../TvMirror.kt`:

- capture: MediaProjection → VirtualDisplay → ImageReader RGBA (960×720 box) → C/NEON → VP8 (hardware encoder; the
  c2 software encoder only when the tablet has none; on the reference tablet's ROM the H.264 encoders are unusable for
  apps, see `probe/`). Encoder timestamps are evenly spaced, and the newest picture is kept and sent when the encoder
  can take it, so a still screen after typing or scrolling shows its final state
- measured on the reference tablet: its Exynos VP8 encoder accepts the full settings (constant bitrate, real-time
  priority, latency); the losses came with irregular input (timestamps that jumped by seconds on a still screen). The c2
  VP8 software encoder with ByteBuffer input fails at its first frame there (gralloc import), so stepping down to it
  only ends mirroring
- a lost encoder is made again at the same level after 0.3 s, 1 s, 2 s; mirroring steps down only to a level that has
  already produced frames, and stops after about 10 losses in a minute, with a plain reason on the tablet and the TV.
  A hardware encoder that is busy at the start (another app plays video) is tried 3 times, then mirroring stops
  ("video chip busy"). The tablet also says why for a failed start, a declined capture, a missing overlay permission,
  a lost link, Android ending the capture and the TV's own stop reason ("The TV says: …")
- key frames: the TV asks for one about once a second while it waits (also on a still screen); the tablet answers
  every ask (at most about once a second): a moving screen with a new key frame, a still screen by sending the frames
  since the last key frame again (log: `mirror: the TV asked for a key frame: …`)
- **Settings › Advanced › Mirroring test options** (off by default; for a test when the picture keeps stopping, from
  the next Mirror screen): encoder settings Full / Real-time (no constant bitrate) / Minimal; "Never change the
  encoder's settings while it runs"; "On a still screen, send the last picture again 5 times a second". The log says
  `mirror: test options: …` at each start
- sound: AudioPlaybackCapture of media/game/unknown usages (apps that forbid capture stay silent), PCM 48 kHz stereo
- TV: MediaCodec VP8 → SurfaceView; AudioTrack; picture held back by the sound's delay; ≤ 0.3 s queue, then skip to
  a key frame; a decoder that fails is made again (200 ms, 400 ms, …), and after 5 failures in 10 s mirroring stops
  with a note
- tablet screen: kept on and dimmed by a 1-pixel overlay (optional permission), power button = stop
- tablet settings that help (adb, reversible): `adb shell appops set dk.pennico.tabcast PROJECT_MEDIA allow` (skips the
  capture dialog where the ROM honours it) and `… SYSTEM_ALERT_WINDOW allow` (the overlay, also in Settings › Mirror
  screen); undo with `… default`. **An uninstall drops them: apply them again after any uninstall** (see Install)
- while mirroring, the remotes, the notification and the lock screen offer no seek or play/pause, only Stop
- everything on the screen and its sound cross the Wi-Fi unencrypted: see "Network and privacy"

## Tab Cast for Mac and Chromecasts without Google TV (0.7.0)

Older Chromecasts (the dongles without Google TV; tested on a 2nd generation) can't run Tab Cast TV. Tab Cast
for Mac uses what every Chromecast already has instead: the **mirroring receiver** (Cast Streaming) for a window or
the screen, and the **Default Media Receiver** for files and links. The sender is `mac/castcore/`, plain C on Apple's
frameworks: discovery (mDNS), the Cast protocol over TLS (its own small protobuf and JSON code, fuzzed with `make -C
mac/castcore fuzz`), Cast Streaming (AES-CTR, RTP/RTCP with the receiver's frame log, NACK and key-frame requests), a
file server with Range requests, and a subtitle converter. `mac/probe-cast/` is a command-line probe of the same code.

In the menu: **Choose the TV** lists the Chromecasts on the Wi-Fi next to the Tab Cast TV. With a Chromecast chosen:

- **Cast a Window / Cast the Whole Screen / Use the TV as a Second Screen**: H.264 and Opus. Qualities: Film (1080p,
  0.4 s behind), Smooth (1080p, 0.2 s), Light (720p, 0.1 s). The bitrate goes down by itself when frames come late.
- **Cast a File…**: ffprobe looks at the file; what the Chromecast plays (MP4/MOV with 8-bit H.264 up to 1080p and
  AAC/MP3, WebM with VP8, sound files) is served as it is, the rest is converted while it plays (ffmpeg,
  VideoToolbox H.264 and AAC into HLS on a fixed 4-second grid: the TV shows the full length and can seek anywhere).
  Subtitle files with the film's name, and text subtitles inside the film, are in the Subtitles menu.
- **Send This Tab to the TV / Send a Link… / Services ▸ Send to the TV with Tab Cast**: yt-dlp finds the page's
  video (best up to 1080p, H.264 and AAC first) and the Mac converts it as above. The page's subtitles are offered.
- **Controls**: Pause/Play, Back 10 s, Forward 30 s, Go To…, the TV's volume and Mute, the Mac's media keys. When
  another phone or computer takes the Chromecast over, Tab Cast stops and says so.

**The link relay.** ffmpeg reads a web video only through a relay on `127.0.0.1` (never reachable from the Wi-Fi),
which sends what the site needs the way a browser would and no further: cookies only to the domains they were set
for; `Authorization` and any other header that isn't plain browser furniture only where the cookies go (with no
cookies, only to the video's own host), only over HTTPS when the video came over HTTPS, and never across a redirect
to another site. HLS playlists are rewritten so their segments and keys come through it too. It follows yt-dlp's
hints for the download (`http_chunk_size`: fetched in pieces of that size; `available_at`: not before that time).
Nothing comes from the browser: no browser cookies are read.

Limits:

- **H.264 only** towards the Chromecast (VP8 is not used).
- **ffmpeg and yt-dlp are optional** (`brew install ffmpeg yt-dlp`): without ffmpeg only the files a Chromecast plays
  as they are work; links need both. **Check This Mac for Casting** says what is installed.
- **The Mac serves or converts while it plays**: it stays awake by itself until the film ends or you stop it.
- Pages that need a login don't work with a Chromecast (no browser cookies, by design), nor do DRM streams. Live
  streams play without seeking.
- macOS asks once whether Tab Cast may **accept incoming connections**: allow it, or the Chromecast can't fetch the
  film (Tab Cast says so when that happens).

**Install with Homebrew.** This repository is also a Homebrew tap (`Casks/tab-cast-mac.rb`):

```
brew tap pennico/tab-cast https://github.com/pennico/tab-cast
brew install --cask pennico/tab-cast/tab-cast-mac
```

Use the full name: Homebrew loads a cask from a tap like this one only once you trust it, and installing it by its
full name trusts this one cask (the short name works after that).

The app is not notarized, so the first launch still needs System Settings › Privacy & Security › **Open Anyway**
(once, as with the zip; Homebrew no longer skips that). The cask is marked `auto_updates`: the app updates itself,
and `brew upgrade` leaves it alone unless you add `--greedy`. `brew uninstall --cask --zap tab-cast-mac` also removes
its settings; the TV pairings stay in the login keychain (Keychain Access, "Tab Cast for Mac") and the Screen
Recording and Accessibility permissions in System Settings.

**Updates (0.7.1).** Tab Cast for Mac asks GitHub's API for this repository's releases once a day (and on Check for
Updates…). The newest `tab-cast-mac-<version>.zip` in a published release (not a draft or pre-release) that also has
a `SHA256SUMS` is the update (`mac/src/update.m`). Before it replaces the app, the zip must match its line in
`SHA256SUMS`, and the unzipped app must have the same bundle id and version as the release says and meet the running
app's own designated requirement (the same signing certificate), so macOS keeps its permissions. A copy signed ad hoc
can't make that check and only opens the release page. Nothing else is sent: the requests carry only
`User-Agent: TabCast-Mac/<version>`.

## Web remote and pairing (0.3.0)

Tab Cast TV also serves a **web remote** on port 46897 (`tv/.../WebRemote.kt`, page `tv/src/main/assets/remote/`),
for Safari on the iPhone (also as a Home Screen web app) and browsers on a computer on the same Wi-Fi. While a film
plays or a screen is mirrored, it hides the page buttons and shows Vol −/+ and one Stop; a film adds Sound and
Subtitles selects (tracks the TV can't play are greyed out). Its **This TV** card has Check for updates and Forget
logins on this TV.

**Pairing** (`link/.../Pairing.kt`) guards both the web remote and the tablet's link:
- The TV shows a 6-digit PIN for 2 minutes, from "Pair a device" on its start screen or when an unknown device
  knocks (at most once per 10 s).
- 5 wrong tries end the PIN and lock pairing: 60 s, then twice as long after each further lockout, up to an hour.
  After 3 lockouts devices can't make the TV show a PIN any more; only "Pair a device" on the TV does, and pressing it
  also ends a lockout (so someone guessing on the Wi-Fi can't keep you out). The tablet and the web page name that
  button.
- Until it is paired, a device may only pair: small messages, a 5 s handshake, at most 2 unpaired links per device
  (8 in all), closed after 3 min; it no longer learns the TV's name, app version, screen or free space.
- A paired device presents a 256-bit token: link HELLO, the `X-TabCast-Token` header, or the `tc` cookie
  (HttpOnly, SameSite=Lax). A cookie-only POST also needs `X-Requested-With: tabcast` (no CSRF).
- The TV stores SHA-256s of the tokens only; "Paired devices" on the TV removes one.
- The web server answers only requests whose `Host` is an IP address or a local name (`localhost`, a name without
  dots, `.local`, `.home.arpa`, `.internal`, `.lan`), else 421, so a web site can't reach it by pointing its own name
  at the TV. A POST whose `Origin` is another host gets 403, and a POST with a body must be
  `Content-Type: application/json` (415 otherwise). The web remote, the relay and the film server limit request
  heads (100 headers, 32 KB, 10 s) and connections per device and in all (503 beyond); the link caps handshakes,
  unpaired links and its send queues; all of them catch every error on a connection, so another device can't crash
  Tab Cast TV.

**Open on TV from other apps:** `POST /api/open` with the token and a JSON body `{"url": …}`
(`Content-Type: application/json`). Two clients:
- `tools/make-shortcut.py` writes an Apple Shortcut for the Share menu that asks for the TV's address and the token
  at import. Sign it on a Mac: `shortcuts sign --mode anyone`.
- The web remote shows a bookmarklet that opens `/open?url=…` (one tap to confirm).

Tests: `PairingTest` (PIN, tries, lockout, expiry, hashes, revoke), `LinkPairingTest` (an unpaired tablet can't
command or push the paired one out), `MiniHttpTest`, `LinkLimitsTest` and `ServerLimitsTest` (the limits above),
`TvSmokeTest` (the whole flow over real HTTP and the link, in Robolectric), `jstest/remote-shot.mjs` (`jstest/run.sh
--remote-shot`: the page in every state against a mocked API, screenshots plus checks that exit 1 on a FAIL line).

## Ad and tracker blocking (0.2.2)

Both apps block ads and trackers with the filter lists Brave and uBlock Origin use: EasyList, EasyPrivacy, uBlock
filters + privacy (shipped in `shared/src/main/assets/filters/`, refreshed by `tools/fetch-filters.sh`) and Peter
Lowe's list (not shipped: the apps download it). The apps download all of them weekly on Wi-Fi into `files/filters/`,
the first time about a minute after the first start; lists that didn't come are tried again after 6, 12 and 24 h,
then with the weekly update.

**Engine:** `shared/.../core/adblock/` is a compact matcher written for this, in Kotlin. Why not Brave's adblock-rust:
it would mean a Rust build from source; per-request matching is microseconds next to the WebView, and the data sits
in primitive arrays (as compact as C); the same code runs in both apps and in the JVM tests.

**How it works:**
- ~100k host rules sit in a hash table of 64-bit host hashes, and 13k pattern rules in a token index.
- Element hiding: site-specific rules apply per frame; generic rules apply only for the classes and ids a page
  actually has (inject.js sends them, at Aggressive).
- A request's type comes from what the page did, not only the address: a `.mp4`/`.m3u8` fetched by the player's own
  script is not taken for a `<video>` ad. Exceptions (which keep embedded players working) apply on the frame's page
  or the top page; blocks are judged on the top page. Wildcards are matched in linear time.
- `$redirect` rules for simple resources answer with a tiny neutral body (empty script, 1x1 GIF, …); rules that need
  a named script shim are skipped.
- Compiled once into `files/filters/engine.bin` (format v2 since 0.6.1). After that a start only reads that file.

**Levels:** Off; Standard (default: third-party requests only, like Brave's default); Aggressive (also first-party,
plus generic element hiding). Per-site levels are set from the tablet's ⋮ menu or the TV remote. Blocked requests get
an empty 403.

**Numbers (desktop JVM):** compile 0.7 s, engine arrays 6.4 MB, cache load 10 ms, 14 µs per request. Replayed
recordings (Standard): Euronews 88 % of 2714 requests blocked, TED 66 %, Dailymotion 23 %, PeerTube 4 %, hls.js
demo 6 %, archive.org 0; no media or player request blocked.

Tests: `FilterEngineTest` (list-syntax semantics), `RealListsTest` (shipped lists: sample verdicts, speed, memory),
`AdblockReplayTest` (jstest recordings, when present), `PackagedListsTest` (the lists load from the built APK).

### "What prevents any site from working instead of a list of sites?"

Grayjay and VLC need per-site code because they don't run the site: they must know how each site hides its video.
Tab Cast runs the page in a real browser engine and takes the stream the page itself plays, so unknown sites work
without a list. The limits are the ones above: DRM, and players with no castable stream (then yt-dlp's ~1,800 site
extractors, then site rules).

## Site rules

Built-in: `shared/src/main/assets/site-rules.json`. Your own: Settings → Site rules (JSON, validated on save; yours
are applied before the built-in ones). Fields (all optional except `match`):

| Field | Meaning |
|---|---|
| `name` | Label |
| `match` | Regex on the page host, e.g. `(^\|\\.)example\\.com$` |
| `prefer` / `ignore` | Regexes on stream URLs: rank first / drop (e.g. ad CDNs) |
| `headers` | Extra headers sent with the stream (TV or relay), e.g. a fixed `Referer` |
| `resolver` | Share target route: `auto` (yt-dlp, then browser), `ytdlp`, `browser` |
| `userAgent` | `desktop`, `mobile` or a literal UA for this site's pages |
| `relay` | `true` = always through the tablet, `false` = never |
| `script` | JavaScript function body run in every frame of matching pages; return a URL or a list of URLs |
| `ytdlpArgs` | Extra yt-dlp options |
| `ytdlpRewrite` | `[regex, replacement]` applied to the page URL before yt-dlp (Vimeo: page → player URL) |
| `ytdlpTryFirst` | yt-dlp options for a quick first try; if it fails, yt-dlp runs without them (YouTube: `player_client=visionos`) |
| `ytdlpAuto` | Regex on the page URL: the browser starts yt-dlp by itself on such pages (video pages, not home/search) |

Built-in rules today: YouTube → yt-dlp; Vimeo → yt-dlp on the player URL (Vimeo's web player gets a
Widevine-encrypted DASH stream, and yt-dlp needs a login for vimeo.com pages but not for `player.vimeo.com`, which
gives plain HLS); Dailymotion → browser (yt-dlp needs curl_cffi impersonation, which the Android build lacks).

## Updates through F-Droid (0.3.3) and self-update (0.5.1, tablet 0.5.4.1)

**Check for updates** is in both apps: on Tab Cast TV's start screen ("Looking for an update…", then "… is up
to date" or the update), in the TV's web remote (This TV card), in the tablet's ⋮ menu and sidebar (opens Settings ›
Updates), and as "Check the TV for updates" in the tablet's TV remote. Nothing installs until someone presses Update.

**Tab Cast TV** and (0.5.4.1) **Tab Cast** are published in an F-Droid repo:
**https://pennico.github.io/tab-cast-fdroid/repo** (GitHub `pennico/tab-cast-fdroid`, Pages; APKs + signed index
only). Tab Cast TV reads that repo itself (`tv/TvUpdates.kt`, `shared/…/update/SelfUpdate.kt`, `link/RepoIndex.kt`):
at start and once a day it downloads `index-v1.jar`, accepts it only if its signer certificate has the pinned SHA-256
fingerprint, and compares the newest Tab Cast TV in it with its own version code. A newer one shows as **Update to
x.y.z** (TV start screen; tablet TV remote › **Update TV app**; web remote banner). The update starts only when
someone presses it: download with progress, SHA-256 against the index, PackageInstaller (Android checks the release
signature). After an update the TV shows its home screen: open Tab Cast TV again. "What's new":
`tools/fdroid/whatsnew/tv-<code>.txt`.

The tablet app does the same (`app/…/update/TabletUpdates.kt`): at start and once a day, a newer version shows in
Settings › **Updates** and as a quiet notification; **Update to x.y.z** downloads, checks the SHA-256 against the
index and hands the APK to Android's installer. "What's new": `tools/fdroid/whatsnew/app-<code>.txt`.

- Release builds are signed with the release key (PKCS12 alias `tab-cast`), the index with a separate F-Droid key.
  Neither is in git: `tools/release.sh` and `tools/publish-fdroid.sh` read them from `$TABCAST_KEYDIR` (base64 PKCS12
  files + a `release.env` with the passwords) into a temp folder.
- `tools/release.sh` (see "Build and test") makes the release APKs; `tools/publish-fdroid.sh` refuses a tree with
  changes or a HEAD that isn't the tag `v<version>`, then: `tools/release.sh` → resets `build/fdroid-checkout/` to the
  published state → `fdroid update` (fdroidserver from `$FDROID` or the PATH, config written to a temp folder, last 3
  versions per app in `repo/`, older in `archive/`) → scans the checkout, the commit identity and the message for
  private patterns → commit + push → waits until Pages serves the new `index-v1.jar`, prints the repo fingerprint.
  `--dry-run` stops before the push (on an untagged tree it runs `tools/release.sh --untagged`, with a warning). An
  APK already in the repo is never replaced (a rebuild has other bytes), so publishing after a tablet-only release
  leaves the TV's APK as it was.
- A release-signed app can't update a debug-signed one: switching means uninstalling once (pairing and settings are
  lost, and so are the adb grants: apply them again, see Install). Debug builds are named `*-debug.apk` for that
  reason; the tablet should only ever get release builds.
- Metadata and the repo icon: `tools/fdroid/`.

## Network and privacy

Tab Cast talks plain TCP and HTTP on the local Wi-Fi: nothing between the tablet, the TV, the Mac and a phone's web
remote is encrypted. Pairing keeps other devices from *controlling* the TV, but anyone on the same Wi-Fi who can
capture its traffic can watch and read it. **Use Tab Cast only on a network you trust** (your own Wi-Fi, not a shared
or public one). What crosses the Wi-Fi unencrypted:

- the link between the tablet and Tab Cast TV (port 46898): page addresses, commands, the remote's live picture of
  the TV page, the pairing token, and with **Open on the TV with my login** that site's cookies from the tablet;
- the web remote (46897): the same for the phone or computer, with its token cookie;
- the relay on the tablet (8642): the stream it passes to the TV (it fetches from the site with the page's cookies;
  those go only to the cast's own hosts, see "How it works");
- the film server on the tablet (a random port): the film and its subtitle file;
- Tab Cast for Mac with a Chromecast: the Cast protocol to the Chromecast is TLS (port 8009) and the mirrored picture
  and sound are encrypted (AES-CTR), but the Mac's file server (a random port, random paths) sends films, converted
  web videos and subtitles to it in plain HTTP; the link relay listens on `127.0.0.1` only;
- FCast (46899): the stream address with the page's headers, including **Cookie** and **Referer**, which the receiver
  sends with every request for that stream;
- **Mirror screen**: the whole screen and its sound, with everything on it (what you type, notifications, other
  apps; only windows that forbid screenshots stay black);
- the TV's log for a "This didn't work" report.

Hosts the apps contact on their own, besides the pages and streams you open (those go to their sites directly, from
the tablet or from the TV):

| Host | App | Why |
|---|---|---|
| `easylist.to`, `ublockorigin.github.io`, `pgl.yoyo.org` | both | ad and tracker filter lists (`shared/src/main/assets/filters/lists.txt`), weekly on Wi-Fi |
| `pennico.github.io` | both | the update site: its signed index at start and once a day, the APK when you press Update |
| `api.github.com`, `github.com` | tablet | yt-dlp updates (weekly if "Update every week" is on, or Update now): the release, its file and its `SHA2-256SUMS` |
| `duckduckgo.com` | tablet | words typed in the address bar that aren't an address |
| `archive.org`, `test-streams.mux.dev`, `hlsjs.video-dev.org`, `framatube.org`, `vimeo.com` (tablet), `www.ted.com` (TV) | both | the public test videos and pages, only when you open one or test a receiver |

yt-dlp itself fetches the page it is asked about from that site, and the tablet's start page loads the thumbnails of
recent casts from their sites (without a Referer). There is no telemetry, no analytics and no crash reporting.
Logs stay on the device until you share them (Settings › Show log › Share, "This didn't work" reports, of
which the newest 10 are kept). Web addresses in the logs keep their scheme, host and path but lose the query string
and fragment (`?…`), which can hold sign-in tokens, unless the tablet's Settings › Advanced › **Detailed log** is on;
the TV's log is always like that.

## Battery optimisation and Doze

Tab Cast offers once, at the first cast, to be exempt from battery optimisation (also in Settings: "Let Tab Cast keep
running with the screen off"), and it works with optimisation left on, as on the reference tablet. Then, in Android's
Doze (screen off and still for a while), the cast service's wake lock doesn't hold, so what the *tablet* starts waits
for Doze's maintenance windows: reconnects,
the notification and the remote's state can lag by minutes, later up to an hour. What the TV starts keeps working:
films (the TV pulls the bytes from the tablet's film server) and the relay (the TV's requests wake the tablet). For a
TV that can't be reached the limits above apply (locks off after 10 min, the cast ends after 2 h or 6 h), measured
on a clock that counts the time the tablet slept.

## Build and test

Toolchain: JDK 17, Android SDK platform 35 + build-tools 35.0.0, NDK 27.2.12479018 (r27c); the Gradle wrapper fetches
Gradle 8.11.1 (AGP 8.7.3, Kotlin 2.0.21) and checks the download against its published SHA-256
(`distributionSha256Sum` in `gradle/wrapper/gradle-wrapper.properties`). `tools/env.sh` uses `JAVA_HOME` +
`ANDROID_HOME`, or a self-contained folder in `TABCAST_TOOLCHAIN` (`jdk17/`, `sdk/`, `gradle-home/`); local settings
can go in a git-ignored `private/env.sh`, which it sources first. The tablet APK is armeabi-v7a only (`ndk {
abiFilters }` in `app/build.gradle.kts`); add `arm64-v8a` there for other devices.

```sh
tools/build.sh            # host C tests + lint + JVM/Robolectric tests + debug APK -> dist/tab-cast-<v>-debug.apk (+ .sha256)
tools/build.sh --replay   # also replays jstest/out recordings through the catch code (network)
tools/build.sh --pair     # tablet app + Tab Cast TV -> dist/tab-cast-<v>-debug.apk + dist/tab-cast-tv-<v>-debug.apk
tools/build.sh --tv       # Tab Cast TV only
tools/build.sh --probe    # the mirroring probe (Gradle property -Pprobe) -> dist/tab-cast-probe-<v>.apk (probe/README.md)
tools/release.sh          # the release: both release APKs from a clean tree at the tag v<version> -> dist/release/
make -C native test       # host tests of the shared C code (build.sh runs them too)
scripts/scan-private.sh   # no private patterns in the tree (maintainers; reads private/patterns.txt)
scripts/scan-apk.sh <apk> # the same for a built APK's strings (dex, native libraries, resources, manifest, assets)
scripts/test-scan-private.sh  # tests of the scan itself
```

Debug APKs are signed with a debug key and don't install over the release-signed apps. **`tools/release.sh`**
refuses a tree with changes or untracked files, or a HEAD that isn't the tag `v<version>` (both apps carry the same
versionName); runs `tools/build.sh --pair`; builds `:app:assembleRelease :tv:assembleRelease` with the release key
from `$TABCAST_KEYDIR`; checks both with `tools/check-release-apk.sh` (package, versionCode and versionName, not
debuggable, signer certificate SHA-256 `4ea83c17…`, the shipped filter lists, the native library, the bundled archives
the same as in the debug build, and `tools/check-third-party.py`: `THIRD_PARTY.md` names every native library, every
library of the bundled Python archive and every Rust crate the FCast SDK's library carries); scans both APKs with
`scripts/scan-apk.sh` (a release needs `PRIVATE_PATTERNS` or `private/patterns.txt`); and only when all of that passed
puts `tab-cast-<v>.apk`, `tab-cast-tv-<v>.apk` and `SHA256SUMS` into `dist/release/` (a failed run leaves none).
`tools/release.sh --untagged` runs the same steps on the tree as it is into `dist/release-untagged/` (a trial, never
published).

The mirroring probe (`probe/`) is not part of the default build: Gradle includes it only with `-Pprobe`.

**Dependency verification:** every dependency and plugin Gradle downloads is checked against the SHA-256 in
`gradle/verification-metadata.xml` (aapt2 for Linux, macOS and Windows included). After changing a dependency, update
it with `./gradlew --write-verification-metadata sha256 <the tasks of a full build>` (for example
`:app:assembleDebug :app:assembleRelease :tv:assembleDebug :tv:assembleRelease` plus lint and tests), and review the
diff: only the new versions should appear, and the entries for other operating systems must stay.

**Signing:** debug builds use `TABCAST_DEBUG_KEYSTORE` when set (keep one key so `adb install -r` updates in place),
else Gradle's `~/.android/debug.keystore`. Release builds need `TABCAST_RELEASE_STORE`, `TABCAST_RELEASE_STORE_PASSWORD`
(and optionally `TABCAST_RELEASE_KEY_ALIAS`); without them `assembleRelease` gives an unsigned APK.

Tests:
- `CoreTest`, `RelayTest` (fake CDN that requires Referer + cookie: HLS chain, keys, DASH redirect, ranges,
  keep-alive, CORS), `YtDlpPickerTest`: pure Kotlin.
- `ScreensSmokeTest`, `TvSmokeTest`: open every screen under Robolectric (Android 14) to catch launch crashes.
- `CatchReplayTest` (opt-in): `jstest/catch.mjs` loads a real page in headless Chromium with `inject.js`, an
  Android user agent and a tablet viewport, records requests + script messages; the test replays them through
  `CatchSession` and probes the winners. Report: `jstest/out/report.md` (recordings stay out of git).
  ```sh
  jstest/setup.sh                      # once: Playwright + Chromium (git-ignored)
  jstest/run.sh hlsjs https://hlsjs.video-dev.org/demo/ 20
  TABCAST_REPLAY=1 ./gradlew testDebugUnitTest --tests '*CatchReplayTest*'
  ```
- `YtDlpPickerTest.realOutputs` (opt-in): `TABCAST_YTJSON=<dir of yt-dlp --dump-single-json files>`.
- `jstest/play.mjs <url> [inject 1|0] [gesture|free]`: does the page's own video play (with/without `inject.js`,
  with the WebView's old "user gesture required" rule or without)?
- `jstest/run.sh --remote-shot` (`jstest/remote-shot.mjs`): the TV's web remote in every state (unpaired, a page,
  banners, a film, a mirrored screen, the This TV card; iPhone light and dark, Mac) against a mocked API, with checks
  that print FAIL lines and exit 1.
- `jstest/shot.mjs` (`jstest/run.sh --shot`): screenshots of the start page (`StartPageTest` writes the HTML to
  `app/build/start-page/`) at 1024×768 CSS px, light and dark, landscape and portrait → `jstest/out/start-*.png`.
- `WebCatcherThreadTest`: the request hook called off the main thread with a WebView that throws there.

Logs on the device: Settings → Show log, or `adb pull /sdcard/Android/data/dk.pennico.tabcast/files/tabcast.log`,
or `adb logcat -s TabCast`. Web addresses show as `host/path?…` unless Settings › Advanced › Detailed log is on.

## Layout

```
app/         the tablet app
  src/main/java/dk/pennico/tabcast/
    cast/    CastManager (FCast SDK), CastService (foreground, notification, volume keys), Devices (store, scan, mDNS)
    files/   FileCast (films from the tablet)
    mirror/  MirrorService, MirrorEncoder, MirrorRecovery (Mirror screen) + src/main/jni/
    tvlink/  TvLink (the connection to Tab Cast TV)
    ytdlp/   YtDlp (youtubedl-android)
    ui/      BrowserActivity, CastSheet, ShareActivity, RemoteActivity, TvRemoteActivity, DevicesActivity, Settings…
shared/      Android library used by both apps: core/ (catching, manifests, relay, rules, adblock), web/WebCatcher +
             AdBlock, AppLog, assets (inject.js, site-rules.json, filters/); its tests
link/        tablet <-> Tab Cast TV wire format, pairing, film cache + file server, F-Droid index check (pure JVM)
tv/          Tab Cast TV: TvActivity, TvPlayer (Media3), TvMirror, TvFilms, WebRemote, TvUpdates/SelfUpdate
native/      shared C (RGBA -> YUV 4:2:0 for the mirroring encoder) + host tests
probe/       mirroring probe (separate debug app): capture/encode/projection measurements on a device
jstest/      headless-Chromium recorder for the catch replay, screenshots
mac/         Tab Cast for Mac (menu bar app; built with make on a Mac)
tools/       env.sh, build.sh (debug APKs), release.sh + check-release-apk.sh + check-third-party.py (release APKs),
             publish-fdroid.sh + fdroid/ (update site: metadata, What's new), fetch-filters.sh, make-licences.py +
             licences/ (the in-app licences page), make-shortcut.py, icon/, run-probe*.sh
scripts/     scan-private.sh, scan-apk.sh, test-scan-private.sh
gradle/      the wrapper (with the distribution's SHA-256) and verification-metadata.xml
```

## Licence

Tab Cast is free software: you can redistribute it and/or modify it under the terms of the GNU General Public
License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later
version. See `LICENSE`; the source files carry SPDX licence headers. Third-party components and filter lists, with
their licences: `THIRD_PARTY.md`. Both apps show the same in a **Licences and source code** page (tablet: Settings ›
Help; Tab Cast TV: its start screen), with the notices the libraries ask for and the full licence texts; it works
offline and is made from `THIRD_PARTY.md` by `tools/make-licences.py`.

Contributions: [CONTRIBUTING.md](CONTRIBUTING.md). Security reports go through private reporting: [SECURITY.md](SECURITY.md).
