# Third-party components

Tab Cast's own code is GPL-3.0-or-later (`LICENSE`). The APKs also contain the components below, each under its own
licence; all are compatible with distributing the apps under the GPL-3.0. Versions are the ones the release builds
resolve (`./gradlew :app:dependencies --configuration releaseRuntimeClasspath`, the same for `:tv`).

Both apps show this list, the full licence texts and the NOTICE files of the Apache libraries on their "Licences and
source code" page (tablet: Settings › Help; TV: the start screen's sidebar). That page is
`shared/src/main/assets/licences.html`, made from this file by `tools/make-licences.py`: run it again after changing
this file or a library version (`python3 tools/make-licences.py --check` says whether the page is up to date).

## Libraries in the APKs

| Component | Used in | Licence | Source |
|---|---|---|---|
| youtubedl-android `library` and `common` 0.18.1 (JunkFood02 fork) | tablet | GPL-3.0 | https://github.com/yausername/youtubedl-android |
| ↳ yt-dlp (bundled, updated at runtime) | tablet | Unlicense | https://github.com/yt-dlp/yt-dlp |
| ↳ CPython 3.12 (`libpython.so`, `libpython.zip.so`) and the libraries its Android build includes (OpenSSL, libffi, zlib, SQLite, bzip2, xz…) | tablet | PSF-2.0; each library its own permissive licence (OpenSSL Apache-2.0, libffi MIT, zlib, bzip2, SQLite and xz public domain…) | https://www.python.org/ |
| ↳ QuickJS (`libqjs.so`, JavaScript runtime for yt-dlp) | tablet | MIT | https://bellard.org/quickjs/ |
| ↳ Jackson core, databind, annotations 2.18.12 (jackson-core includes FastDoubleParser and Schubfach) | tablet | Apache-2.0 (FastDoubleParser and Schubfach MIT; parts of FastDoubleParser BSL-1.0 and BSD-2-Clause) | https://github.com/FasterXML/jackson |
| ↳ Apache Commons Compress 1.27.1, Commons IO 2.18.0, Commons Lang 3.18.0, Commons Codec 1.17.1 | tablet | Apache-2.0 | https://commons.apache.org/ |
| FCast sender SDK `sender-sdk-minimal` 0.4.1 (FUTO; Rust core `libfcast_sender_sdk.so` with its crates) | tablet | MIT (FCast project); the crates MIT and/or Apache-2.0 | https://gitlab.futo.org/videostreaming/fcast |
| JNA 5.13.0 (`libjnidispatch.so`, used by the FCast SDK's bindings) | tablet | Apache-2.0 or LGPL-2.1-or-later (dual; used under Apache-2.0) | https://github.com/java-native-access/jna |
| Material Components for Android 1.12.0 | tablet | Apache-2.0 | https://github.com/material-components/material-components-android |
| AndroidX Media3 1.9.4 (common, container, database, datasource, decoder, extractor, ExoPlayer, HLS, DASH, UI) | TV | Apache-2.0 | https://github.com/androidx/media |
| Guava 33.8.0-android, failureaccess 1.0.3 (used by Media3; the TV asks for a newer Guava than Media3 does) | TV | Apache-2.0 | https://github.com/google/guava |
| JSpecify annotations 1.0.1 (used by Guava) | TV | Apache-2.0 | https://github.com/jspecify/jspecify |
| Guava `listenablefuture` 1.0 (tablet; on the TV the empty 9999.0 placeholder) | both | Apache-2.0 | https://github.com/google/guava |
| AndroidX (core, appcompat, activity, fragment, lifecycle, webkit, media, recyclerview, emoji2 and the other AndroidX libraries these pull in) | both | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| Kotlin standard library 2.0.21 (tablet also the `-jdk7`/`-jdk8` 1.8.22 parts), kotlinx.coroutines 1.9.0 | both | Apache-2.0 | https://github.com/JetBrains/kotlin, https://github.com/Kotlin/kotlinx.coroutines |
| JetBrains annotations 23.0.0 | both | Apache-2.0 | https://github.com/JetBrains/java-annotations |
| Error Prone annotations 2.15.0 (used by Material Components) | tablet | Apache-2.0 | https://github.com/google/error-prone |
| Android NDK toolchain (r27c): only the C runtime pieces the compiler links into `libtcmirror.so` | tablet | Apache-2.0 with LLVM exception | https://developer.android.com/ndk |

The C code in `native/` and `app/src/main/jni/` is Tab Cast's own. Some vector icons in `res/drawable/` follow the
shapes of Google's Material Icons (Apache-2.0).

## Ad and tracker filter lists

| List | Shipped in the APKs | Licence | Source |
|---|---|---|---|
| EasyList | yes | GPL-3.0-or-later or CC BY-SA 3.0 Unported-or-later (dual; "The EasyList authors" must be attributed) | https://easylist.to/pages/licence.html |
| EasyPrivacy | yes | same as EasyList | https://easylist.to/ |
| uBlock filters, uBlock filters – Privacy (uAssets) | yes | GPL-3.0 | https://github.com/uBlockOrigin/uAssets |
| Peter Lowe's ad and tracking server list | **no**: the apps download it from its site with the weekly list update | none stated (the site invites people to use it) | https://pgl.yoyo.org/adservers/ |

The apps show this attribution in Settings › Help (tablet), on the start screen (TV) and on the "Licences and source
code" page. The lists
are refreshed in the source tree with `tools/fetch-filters.sh`; lists marked `download` in
`shared/src/main/assets/filters/lists.txt` are never shipped.

## Test data

- `link/src/test/resources/index-v1.jar`: a copy of Tab Cast's own F-Droid repo index (public), for `RepoIndexTest`.
- Test pages named in the apps and tests (archive.org's Big Buck Bunny, the hls.js demo, a Framatube PeerTube video,
  a Vimeo staff pick, a TED talk) are links only; nothing from them is in the tree.
