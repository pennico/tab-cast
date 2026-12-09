#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Makes the apps' "Licences and source code" page: shared/src/main/assets/licences.html.

Both apps (tablet Settings > Help, the TV's start screen) open that page. It holds:
  - Tab Cast's own licence line and the source code address,
  - THIRD_PARTY.md (every library in the APKs, its version, licence and source), without its "Test data" part,
  - the notices the licences ask for: the MIT copyright notices (tools/licences/MIT-*.txt and the ones bundled inside
    jackson-core), the notices of the libraries in the bundled Python build (tools/licences/python/) and of the Rust
    crates in the FCast SDK that are not used under Apache-2.0 (tools/licences/rust/), the EasyList attribution,
    JNA's licence choice, and the NOTICE file of every Apache library that ships one, read from the library jars in
    the Gradle cache,
  - the full licence texts: GPL-3.0 (LICENSE), Apache-2.0, MPL-2.0, the CPython licence (PSF-2.0) and the Unlicense
    (tools/licences/).

Usage (from the repo root, after a build so the Gradle cache holds the jars):
    . tools/env.sh && python3 tools/make-licences.py           # writes the page
    . tools/env.sh && python3 tools/make-licences.py --check   # exit 1 if the page is not up to date

Run it again after changing THIRD_PARTY.md, a file in tools/licences/ or a library version; when a version changes,
also update the versions in NOTICE_JARS below and in shared/src/test/.../LicencesPageTest.kt. The Gradle cache is
$GRADLE_USER_HOME (tools/env.sh sets it) or ~/.gradle. The page is plain HTML: no scripts, nothing from the network.
"""
import glob
import html
import io
import os
import re
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "shared", "src", "main", "assets", "licences.html")
TEXTS = os.path.join(ROOT, "tools", "licences")
SOURCE_URL = "https://github.com/pennico/tab-cast"
OWN_LINE = "Tab Cast is free software, GPL-3.0-or-later. Source code: " + SOURCE_URL

# (title, Maven coordinates, files inside the jar or the aar's classes.jar) - the notices taken from the libraries.
NOTICE_JARS = [
    ("Jackson core 2.18.12", "com.fasterxml.jackson.core:jackson-core:2.18.12", ["META-INF/NOTICE"]),
    ("Jackson databind 2.18.12", "com.fasterxml.jackson.core:jackson-databind:2.18.12", ["META-INF/NOTICE"]),
    ("Jackson annotations 2.18.12", "com.fasterxml.jackson.core:jackson-annotations:2.18.12", ["META-INF/NOTICE"]),
    ("Apache Commons Compress 1.27.1", "org.apache.commons:commons-compress:1.27.1", ["META-INF/NOTICE.txt"]),
    ("Apache Commons IO 2.18.0", "commons-io:commons-io:2.18.0", ["META-INF/NOTICE.txt"]),
    ("Apache Commons Lang 3.18.0", "org.apache.commons:commons-lang3:3.18.0", ["META-INF/NOTICE.txt"]),
    ("Apache Commons Codec 1.17.1", "commons-codec:commons-codec:1.17.1", ["META-INF/NOTICE.txt"]),
]
# MIT and similar notices: (title, text file in tools/licences/ or (coordinates, file in the jar)).
MIT_NOTICES = [
    ("FCast sender SDK (FUTO)", "MIT-fcast-sdk.txt"),
    ("QuickJS", "MIT-quickjs.txt"),
    ("libffi (in the Python build)", "MIT-libffi.txt"),
    ("bzip2 (in the Python build)", "python/bzip2.txt"),
    ("zlib (in the Python build)", "python/zlib.txt"),
    ("Expat (in the Python build)", "python/expat.txt"),
    ("ncurses (in the Python build)", "python/ncurses.txt"),
    ("crypt(3) by Michael Dipperstein, libcrypt (in the Python build; the licence as Termux ships it)", "python/termux-libcrypt.txt"),
    ("libandroid-support (in the Python build)", "python/termux-libandroid-support.txt"),
    ("libandroid-posix-semaphore (in the Python build)", "python/termux-libandroid-posix-semaphore.txt"),
    ("PyCryptodome (in the Python build)", "python/pycryptodome.txt"),
    ("Rust crate ring (in the FCast SDK)", "rust/ring.txt"),
    ("Rust crate rustls-webpki (in the FCast SDK)", "rust/rustls-webpki.txt"),
    ("Rust crate untrusted (in the FCast SDK)", "rust/untrusted.txt"),
    ("Rust crate subtle (in the FCast SDK)", "rust/subtle.txt"),
    ("Rust crate tokio (in the FCast SDK)", "rust/tokio.txt"),
    ("Rust crate bytes (in the FCast SDK)", "rust/bytes.txt"),
    ("Rust crate mio (in the FCast SDK)", "rust/mio.txt"),
    ("Rust crate slab (in the FCast SDK)", "rust/slab.txt"),
    ("Rust crate http-range (in the FCast SDK)", "rust/http-range.txt"),
    ("Rust crate cargo_metadata (in the FCast SDK)", "rust/cargo_metadata.txt"),
    ("Rust crates icu_*, litemap, potential_utf, tinystr, writeable, yoke, zerofrom, zerotrie, zerovec (ICU4X, in the "
     "FCast SDK)", "rust/unicode-3.0-icu4x.txt"),
    ("FastDoubleParser (in Jackson core)", ("com.fasterxml.jackson.core:jackson-core:2.18.12", "META-INF/FastDoubleParser-LICENSE")),
    ("FastDoubleParser's third-party parts: fast_double_parser (BSL-1.0), fast_float (MIT), bigint (BSD-2-Clause)",
     ("com.fasterxml.jackson.core:jackson-core:2.18.12", "META-INF/FastDoubleParser-ThirdParty-LICENSE")),
    ("Schubfach (in Jackson core)", ("com.fasterxml.jackson.core:jackson-core:2.18.12", "META-INF/Schubfach-LICENSE")),
    ("JNA: licence choice", ("net.java.dev.jna:jna:5.13.0", "META-INF/LICENSE")),
]
FULL_TEXTS = [
    ("GNU General Public License, version 3 (Tab Cast, youtubedl-android, GNU Readline, GNU dbm, Mutagen, the uBlock "
     "and EasyList filter lists)", os.path.join(ROOT, "LICENSE")),
    ("Apache License, version 2.0", os.path.join(TEXTS, "Apache-2.0.txt")),
    ("Mozilla Public License, version 2.0 (the uniffi crates in the FCast SDK, Mozilla's CA certificate list in the "
     "Python build; their source: https://crates.io/crates/uniffi and https://curl.se/docs/caextract.html)",
     os.path.join(TEXTS, "MPL-2.0.txt")),
    ("CPython licence (PSF License Agreement, version 2, and Python's history)", os.path.join(TEXTS, "Python-3.12-LICENSE.txt")),
    ("The Unlicense (yt-dlp)", os.path.join(TEXTS, "Unlicense.txt")),
]


def gradle_cache():
    home = os.environ.get("GRADLE_USER_HOME") or os.path.join(os.path.expanduser("~"), ".gradle")
    return os.path.join(home, "caches", "modules-2", "files-2.1")


def jar_file(coords, name):
    group, artifact, version = coords.split(":")
    found = []
    for ext in ("jar", "aar"):
        found += glob.glob(os.path.join(gradle_cache(), group, artifact, version, "*", f"{artifact}-{version}.{ext}"))
    if not found:
        sys.exit(f"make-licences: {coords} is not in the Gradle cache ({gradle_cache()}): build the apps first "
                 "(. tools/env.sh, then ./gradlew assembleDebug)")
    z = zipfile.ZipFile(found[0])
    if found[0].endswith(".aar"):
        z = zipfile.ZipFile(io.BytesIO(z.read("classes.jar")))
    return z.read(name).decode("utf-8")


def inline(s):
    """Markdown inline text to HTML: escaping, `code`, **bold**, bare https links."""
    out = []
    for i, part in enumerate(re.split(r"`([^`]*)`", s)):
        if i % 2:
            out.append("<code>" + html.escape(part) + "</code>")
            continue
        t = html.escape(part, quote=False)
        t = re.sub(r"\*\*(.+?)\*\*", r"<b>\1</b>", t)
        t = re.sub(r"(https?://[^\s,;)<]+)", r'<a href="\1">\1</a>', t)
        out.append(t)
    return "".join(out)


def markdown(md):
    """The small Markdown subset THIRD_PARTY.md uses: headings, tables, paragraphs and lists."""
    out, para, table, items = [], [], [], []

    def flush():
        if para:
            text = " ".join(para)
            if "make-licences" not in text:  # the note for people building the apps stays out of the page
                out.append("<p>" + inline(text) + "</p>")
            para.clear()
        if table:
            rows = [[c.strip() for c in r.strip().strip("|").split("|")] for r in table if not re.match(r"^\|[-| ]+\|$", r.strip())]
            out.append("<table>")
            out.append("<tr>" + "".join("<th>" + inline(c) + "</th>" for c in rows[0]) + "</tr>")
            for r in rows[1:]:
                out.append("<tr>" + "".join("<td>" + inline(c) + "</td>" for c in r) + "</tr>")
            out.append("</table>")
            table.clear()
        if items:
            out.append("<ul>" + "".join("<li>" + inline(i) + "</li>" for i in items) + "</ul>")
            items.clear()

    for line in md.splitlines():
        s = line.rstrip()
        if s.startswith("#"):
            flush()
            level = len(s) - len(s.lstrip("#"))
            out.append(f"<h{level + 1}>" + inline(s.lstrip("#").strip()) + f"</h{level + 1}>")
        elif s.startswith("|"):
            if para or items:
                flush()
            table.append(s)
        elif s.startswith("- "):
            if para or table:
                flush()
            items.append(s[2:])
        elif not s:
            flush()
        elif items and line.startswith("  "):
            items[-1] += " " + s.strip()
        else:
            if table:
                flush()
            para.append(s.strip())
    flush()
    return "\n".join(out)


def third_party():
    md = open(os.path.join(ROOT, "THIRD_PARTY.md"), encoding="utf-8").read()
    md = re.split(r"(?m)^## Test data", md)[0]
    md = re.sub(r"(?m)\A# .*\n", "", md)  # the page has its own title
    return markdown(md)


def pre(text):
    return "<pre>" + html.escape(text.strip("\n")) + "</pre>"


def page():
    parts = [
        "<!DOCTYPE html>",
        "<!-- Made by tools/make-licences.py from THIRD_PARTY.md and tools/licences/: edit those and run it again. -->",
        '<html lang="en"><head><meta charset="utf-8">',
        '<meta name="viewport" content="width=device-width, initial-scale=1">',
        "<title>Licences and source code</title>",
        "<style>body{font-family:sans-serif;margin:1em 1.5em;line-height:1.4;max-width:60em}"
        "table{border-collapse:collapse;margin:.5em 0}td,th{border:1px solid #bbb;padding:.3em .5em;vertical-align:top;text-align:left}"
        "pre{white-space:pre-wrap;word-wrap:break-word;font-size:.85em;background:#f4f4f4;padding:.6em}"
        "h2{margin-top:1.6em}code{font-size:.95em}</style>",
        "</head><body>",
        "<h1>Licences and source code</h1>",
        "<p><b>" + inline(OWN_LINE) + "</b></p>",
        "<p>You may share and change it under the terms of the GNU General Public License, version 3 or (at your option) "
        "any later version; the full text is at the end of this page. It comes with no warranty.</p>",
        '<p>Contents: <a href="#parts">Parts of other projects</a> · <a href="#notices">Notices</a> · '
        '<a href="#texts">Licence texts</a></p>',
        '<h2 id="parts">Parts of other projects</h2>',
        third_party(),
        '<h2 id="notices">Notices</h2>',
        "<h3>EasyList and EasyPrivacy</h3>",
        "<p>EasyList and EasyPrivacy, by The EasyList authors (" + inline("https://easylist.to/") + "), are used under the "
        "GNU General Public License, version 3 or later. They are also available under the Creative Commons "
        "Attribution-ShareAlike 3.0 Unported licence (" + inline("https://creativecommons.org/licenses/by-sa/3.0/") + ").</p>",
        "<h3>Rust crates in the FCast sender SDK</h3>",
        "<p>The FCast sender SDK's core (<code>libfcast_sender_sdk.so</code>) is built from the Rust crates listed above, "
        "copyright their authors. Those that offer Apache-2.0 are used under it; the notices of the others follow.</p>",
    ]
    for title, src in MIT_NOTICES:
        text = open(os.path.join(TEXTS, src), encoding="utf-8").read() if isinstance(src, str) else jar_file(*src)
        parts += ["<h3>" + html.escape(title) + "</h3>", pre(text)]
    parts.append("<h3>NOTICE files of the Apache-2.0 libraries</h3>")
    for title, coords, names in NOTICE_JARS:
        for name in names:
            parts += ["<h4>" + html.escape(title) + "</h4>", pre(jar_file(coords, name))]
    parts.append('<h2 id="texts">Licence texts</h2>')
    for title, path in FULL_TEXTS:
        parts += ["<h3>" + html.escape(title) + "</h3>", pre(open(path, encoding="utf-8").read())]
    parts.append("</body></html>")
    return "\n".join(parts) + "\n"


def main():
    args = sys.argv[1:]
    if args not in ([], ["--check"]):
        sys.exit(__doc__)
    new = page()
    old = open(OUT, encoding="utf-8").read() if os.path.exists(OUT) else None
    if args == ["--check"]:
        if new != old:
            sys.exit("make-licences: " + os.path.relpath(OUT, ROOT) + " is not up to date: run python3 tools/make-licences.py")
        print("make-licences: " + os.path.relpath(OUT, ROOT) + " is up to date")
        return
    if new != old:
        with open(OUT, "w", encoding="utf-8") as f:
            f.write(new)
    print("make-licences: wrote " + os.path.relpath(OUT, ROOT) + f" ({len(new.encode())} bytes)")


if __name__ == "__main__":
    main()
