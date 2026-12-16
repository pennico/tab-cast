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
| youtubedl-android `library` and `common` 0.18.1 (Maven group `io.github.junkfood02.youtubedl-android`) | tablet | GPL-3.0 | https://github.com/yausername/youtubedl-android/tree/0.18.1 (tag 0.18.1, commit d725d5c9a18c3a99a13ee0308bf78275dc310760) |
| ↳ yt-dlp (bundled, updated at runtime) | tablet | Unlicense | https://github.com/yt-dlp/yt-dlp |
| ↳ CPython 3.12 (`libpython.so`, and in the archive `libpython.zip.so` Python itself: `libpython3.12.so`, `libpython3.so` and the standard library) | tablet | PSF-2.0 | https://www.python.org/ |
| ↳ the other libraries in `libpython.zip.so`: see "In the bundled Python build" below | tablet | each its own (below) | |
| ↳ QuickJS (`libqjs.so`, JavaScript runtime for yt-dlp) | tablet | MIT | https://bellard.org/quickjs/ |
| ↳ Jackson core, databind, annotations 2.18.12 (jackson-core includes FastDoubleParser and Schubfach) | tablet | Apache-2.0 (FastDoubleParser and Schubfach MIT; parts of FastDoubleParser BSL-1.0 and BSD-2-Clause) | https://github.com/FasterXML/jackson |
| ↳ Apache Commons Compress 1.27.1, Commons IO 2.18.0, Commons Lang 3.18.0, Commons Codec 1.17.1 | tablet | Apache-2.0 | https://commons.apache.org/ |
| FCast sender SDK `sender-sdk-minimal` 0.4.1 (FUTO; Rust core `libfcast_sender_sdk.so` with its crates, see "Rust crates in the FCast sender SDK" below) | tablet | MIT (FCast project); the crates MIT, Apache-2.0, ISC, BSD-3-Clause, Unicode-3.0, MPL-2.0 (each crate below) | https://gitlab.futo.org/videostreaming/fcast |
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
| Android NDK toolchain (r27c): only the C runtime pieces the compiler links into `libtcmirror.so` (the C++ runtime in the Python archive is listed below) | tablet | Apache-2.0 with LLVM exception | https://developer.android.com/ndk |

The C code in `native/` and `app/src/main/jni/` is Tab Cast's own. Some vector icons in `res/drawable/` follow the
shapes of Google's Material Icons (Apache-2.0).


### In the bundled Python build (`libpython.zip.so`)

The youtubedl-android library ships CPython as an archive built from Termux packages
(https://github.com/termux/termux-packages, which holds the build recipe of each library: the upstream source address,
its SHA-256 and Termux's patches). youtubedl-android does not record which Termux commit it built from (its 0.18.1
archive came with the commit "Bump python 3.12.11", 2025-09-27). The versions found in the archive are the ones the
Termux recipes have together from commit c855a09b4cd7efea1fd80a34b3f428ea18645205 (2025-09-25) up to the parent of
860d189e7280b1bc49a30c62a08d80509250193d (2025-10-18, which moves Python to 3.12.12): the recipes at
https://github.com/termux/termux-packages/tree/c855a09b4cd7efea1fd80a34b3f428ea18645205/packages
are the reference for the sources below. Besides Python itself the archive holds:

| Component | Licence | Source |
|---|---|---|
| OpenSSL 3.5.2 (`libssl`, `libcrypto`, `engines-3`, `ossl-modules`) | Apache-2.0 | https://www.openssl.org/ |
| libffi (`libffi`) | MIT | https://sourceware.org/libffi/ |
| zlib 1.3.1 (`libz`) | Zlib | https://www.zlib.net/ |
| bzip2 1.0.8 (`libbz2`) | bzip2-1.0.6 (BSD-style; its notice below) | https://sourceware.org/bzip2/ |
| XZ Utils 5.8.1 (`liblzma`) | 0BSD | https://tukaani.org/xz/ |
| SQLite 3.50.4 (`libsqlite3`) | public domain | https://www.sqlite.org/ |
| Expat 2.7.3 (`libexpat`) | MIT | https://libexpat.github.io/ |
| ncurses 6.5 (`libncurses`, `libncursesw`, `libtinfo`, `libtic`, `libform`, `libformw`, `libmenu`, `libmenuw`, `libpanel`, `libpanelw`, `libcurses`, `libtermcap`) | X11 (MIT-style) | https://invisible-island.net/ncurses/ |
| GNU Readline 8.3 with official patch 1 (Termux 8.3.1; `libreadline`, `libhistory`) | GPL-3.0-or-later | https://ftp.gnu.org/gnu/readline/readline-8.3.tar.gz and https://ftp.gnu.org/gnu/readline/readline-8.3-patches/ ; recipe and patches: https://github.com/termux/termux-packages/tree/c855a09b4cd7efea1fd80a34b3f428ea18645205/packages/readline |
| GNU dbm 1.26 (`libgdbm`, `libgdbm_compat`) | GPL-3.0-or-later | https://ftp.gnu.org/gnu/gdbm/gdbm-1.26.tar.gz ; recipe: https://github.com/termux/termux-packages/tree/c855a09b4cd7efea1fd80a34b3f428ea18645205/packages/gdbm |
| Termux's crypt(3) implementation (`libcrypt`) | BSD-2-Clause | https://github.com/termux/termux-packages/tree/master/packages/libcrypt |
| Termux libandroid-support (`libandroid-support`) | Apache-2.0 and MIT (parts from musl) | https://github.com/termux/libandroid-support |
| Termux libandroid-posix-semaphore (`libandroid-posix-semaphore`) | MIT (from musl) | https://github.com/termux/termux-packages/tree/master/packages/libandroid-posix-semaphore |
| LLVM libc++ (`libc++_shared`) | Apache-2.0 with LLVM exception | https://github.com/llvm/llvm-project |
| Mozilla's CA certificate list (`cert.pem`) | MPL-2.0 | https://curl.se/docs/caextract.html |
| PyCryptodome 3.23.0 (Python package `Cryptodome`) | BSD-2-Clause and public domain | https://www.pycryptodome.org/ |
| Mutagen 1.47.0 (Python package `mutagen`) | GPL-2.0-or-later | https://github.com/quodlibet/mutagen/tree/release-1.47.0 (tag release-1.47.0, commit e38a475b4e00e248e04c50901d75b526464550d3) |
| QuickJS (`libquickjs.a`, used to build `libqjs.so`) | MIT | https://bellard.org/quickjs/ |

### Rust crates in the FCast sender SDK (`libfcast_sender_sdk.so`)

The crates the SDK's Android build links in: `cargo tree -p fcast-sender-sdk --no-default-features --features
_android_defaults --target aarch64-linux-android -e normal,no-proc-macro` at FCast commit 34dd2e1a, whose lock file
has the crate versions found in the shipped library. Also linked in: the Rust standard library (MIT OR Apache-2.0).
Crates that offer Apache-2.0 are used under it (its text is at the end of the page); the notices of the others are
below. Source of every crate: https://crates.io/

| Crate | Version | Licence |
|---|---|---|
| addr2line | 0.25.1 | Apache-2.0 OR MIT |
| adler2 | 2.0.1 | 0BSD OR MIT OR Apache-2.0 |
| aho-corasick | 1.1.4 | Unlicense OR MIT |
| android_log-sys | 0.3.2 | MIT OR Apache-2.0 |
| android_logger | 0.15.1 | MIT OR Apache-2.0 |
| anstream | 0.6.21 | MIT OR Apache-2.0 |
| anstyle | 1.0.13 | MIT OR Apache-2.0 |
| anstyle-parse | 0.2.7 | MIT OR Apache-2.0 |
| anstyle-query | 1.1.5 | MIT OR Apache-2.0 |
| anyhow | 1.0.100 | MIT OR Apache-2.0 |
| backtrace | 0.3.76 | MIT OR Apache-2.0 |
| base64 | 0.22.1 | MIT OR Apache-2.0 |
| bitflags | 2.10.0 | MIT OR Apache-2.0 |
| bytes | 1.11.0 | MIT |
| camino | 1.2.1 | MIT OR Apache-2.0 |
| cargo-platform | 0.1.9 | MIT OR Apache-2.0 |
| cargo_metadata | 0.19.2 | MIT |
| cfg-if | 1.0.4 | MIT OR Apache-2.0 |
| colorchoice | 1.0.4 | MIT OR Apache-2.0 |
| env_filter | 0.1.4 | MIT OR Apache-2.0 |
| env_logger | 0.11.8 | MIT OR Apache-2.0 |
| equivalent | 1.0.2 | Apache-2.0 OR MIT |
| errno | 0.3.14 | MIT OR Apache-2.0 |
| fastrand | 2.3.0 | Apache-2.0 OR MIT |
| form_urlencoded | 1.2.2 | MIT OR Apache-2.0 |
| futures | 0.3.31 | MIT OR Apache-2.0 |
| futures-channel | 0.3.31 | MIT OR Apache-2.0 |
| futures-core | 0.3.31 | MIT OR Apache-2.0 |
| futures-executor | 0.3.31 | MIT OR Apache-2.0 |
| futures-io | 0.3.31 | MIT OR Apache-2.0 |
| futures-sink | 0.3.31 | MIT OR Apache-2.0 |
| futures-task | 0.3.31 | MIT OR Apache-2.0 |
| futures-util | 0.3.31 | MIT OR Apache-2.0 |
| getrandom | 0.2.16 | MIT OR Apache-2.0 |
| getrandom | 0.3.4 | MIT OR Apache-2.0 |
| gimli | 0.32.3 | MIT OR Apache-2.0 |
| hashbrown | 0.16.1 | MIT OR Apache-2.0 |
| heck | 0.5.0 | MIT OR Apache-2.0 |
| http-range | 0.1.5 | MIT |
| icu_collections | 2.1.1 | Unicode-3.0 |
| icu_locale_core | 2.1.1 | Unicode-3.0 |
| icu_normalizer | 2.1.1 | Unicode-3.0 |
| icu_normalizer_data | 2.1.1 | Unicode-3.0 |
| icu_properties | 2.1.1 | Unicode-3.0 |
| icu_properties_data | 2.1.1 | Unicode-3.0 |
| icu_provider | 2.1.1 | Unicode-3.0 |
| idna | 1.1.0 | MIT OR Apache-2.0 |
| idna_adapter | 1.2.1 | Apache-2.0 OR MIT |
| indexmap | 2.12.1 | Apache-2.0 OR MIT |
| is_terminal_polyfill | 1.70.2 | MIT OR Apache-2.0 |
| itoa | 1.0.15 | MIT OR Apache-2.0 |
| jiff | 0.2.16 | Unlicense OR MIT |
| libc | 0.2.177 | MIT OR Apache-2.0 |
| litemap | 0.8.1 | Unicode-3.0 |
| log | 0.4.28 | MIT OR Apache-2.0 |
| log-panics | 2.1.0 | MIT OR Apache-2.0 |
| memchr | 2.7.6 | Unlicense OR MIT |
| miniz_oxide | 0.8.9 | MIT OR Zlib OR Apache-2.0 |
| mio | 1.1.0 | MIT |
| object | 0.37.3 | Apache-2.0 OR MIT |
| once_cell | 1.21.3 | MIT OR Apache-2.0 |
| percent-encoding | 2.3.2 | MIT OR Apache-2.0 |
| pin-project-lite | 0.2.16 | Apache-2.0 OR MIT |
| pin-utils | 0.1.0 | MIT OR Apache-2.0 |
| potential_utf | 0.1.4 | Unicode-3.0 |
| prost | 0.14.1 | Apache-2.0 |
| regex | 1.12.2 | MIT OR Apache-2.0 |
| regex-automata | 0.4.13 | MIT OR Apache-2.0 |
| regex-syntax | 0.8.8 | MIT OR Apache-2.0 |
| ring | 0.17.14 | Apache-2.0 AND ISC |
| rustc-demangle | 0.1.26 | MIT OR Apache-2.0 |
| rustix | 1.1.2 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT |
| rustls | 0.23.35 | Apache-2.0 OR ISC OR MIT |
| rustls-pki-types | 1.13.0 | MIT OR Apache-2.0 |
| rustls-webpki | 0.103.8 | ISC |
| ryu | 1.0.20 | Apache-2.0 OR BSL-1.0 |
| semver | 1.0.27 | MIT OR Apache-2.0 |
| serde | 1.0.228 | MIT OR Apache-2.0 |
| serde_core | 1.0.228 | MIT OR Apache-2.0 |
| serde_json | 1.0.145 | MIT OR Apache-2.0 |
| slab | 0.4.11 | MIT |
| smallvec | 1.15.1 | MIT OR Apache-2.0 |
| socket2 | 0.6.1 | MIT OR Apache-2.0 |
| stable_deref_trait | 1.2.1 | MIT OR Apache-2.0 |
| static_assertions | 1.1.0 | MIT OR Apache-2.0 |
| subtle | 2.6.1 | BSD-3-Clause |
| tempfile | 3.23.0 | MIT OR Apache-2.0 |
| thiserror | 2.0.17 | MIT OR Apache-2.0 |
| tinystr | 0.8.2 | Unicode-3.0 |
| tokio | 1.48.0 | MIT |
| tokio-rustls | 0.26.4 | MIT OR Apache-2.0 |
| uniffi | 0.29.5 | MPL-2.0 |
| uniffi_core | 0.29.5 | MPL-2.0 |
| uniffi_pipeline | 0.29.5 | MPL-2.0 |
| untrusted | 0.9.0 | ISC |
| url | 2.5.7 | MIT OR Apache-2.0 |
| utf8_iter | 1.0.4 | Apache-2.0 OR MIT |
| utf8parse | 0.2.2 | Apache-2.0 OR MIT |
| uuid | 1.18.1 | Apache-2.0 OR MIT |
| writeable | 0.6.2 | Unicode-3.0 |
| yoke | 0.8.1 | Unicode-3.0 |
| zerofrom | 0.1.6 | Unicode-3.0 |
| zeroize | 1.8.2 | Apache-2.0 OR MIT |
| zerotrie | 0.2.3 | Unicode-3.0 |
| zerovec | 0.11.5 | Unicode-3.0 |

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
