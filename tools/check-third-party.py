#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Checks that THIRD_PARTY.md names what an APK really ships (tools/check-release-apk.sh runs it on both apps):
  - every native library lib/<abi>/*.so, by its file name,
  - in the bundled Python archive (lib/<abi>/libpython.zip.so): every library under usr/lib/ (by its name without
    .so and the version, e.g. `libreadline`, or its folder, e.g. `engines-3`), every package in site-packages and
    the CA list `cert.pem`,
  - in the FCast SDK's Rust core (libfcast_sender_sdk.so): every crate whose source path the library carries
    (registry/src/<index>/<crate>-<version>/), as a row `| <crate> | <version> |` of the crate table.
The names are looked up in THIRD_PARTY.md without regard to case. Prints what is missing; exit 1 if anything is.
    python3 tools/check-third-party.py <apk>...
"""
import io
import os
import re
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CRATE = re.compile(rb"registry/src/[^/\x00]+/([A-Za-z0-9_-]+?)-([0-9]+\.[0-9]+\.[0-9]+[A-Za-z0-9.+-]*)/")


def python_names(data):
    names = set()
    for n in zipfile.ZipFile(io.BytesIO(data)).namelist():
        if n.endswith("/"):
            continue
        m = re.match(r"usr/lib/python3\.\d+/site-packages/([^/]+)/", n)
        if m:
            names.add(m.group(1))
        elif n.startswith("usr/lib/python3."):
            continue  # Python itself (the CPython row)
        elif n.startswith("usr/lib/"):
            rest = n[len("usr/lib/"):]
            if "/" in rest:
                names.add(rest.split("/")[0])
            elif ".so" in rest:
                names.add(rest[:rest.index(".so")])
        elif n.endswith("/cert.pem"):
            names.add("cert.pem")
    return names


def check(apk, text, low):
    missing = []
    z = zipfile.ZipFile(apk)
    for n in z.namelist():
        if not re.match(r"lib/[^/]+/[^/]+\.so$", n):
            continue
        base = n.rsplit("/", 1)[1]
        if base.lower() not in low:
            missing.append(f"native library {base}")
        if base.endswith(".zip.so"):
            missing += [f"{base}: {x}" for x in sorted(python_names(z.read(n))) if x.lower() not in low]
        else:
            for crate, ver in sorted(set(CRATE.findall(z.read(n)))):
                c, v = crate.decode(), ver.decode()
                if not re.search(rf"(?m)^\| {re.escape(c)} \| {re.escape(v)} \|", text):
                    missing.append(f"{base}: Rust crate {c} {v}")
    return sorted(set(missing))


def main():
    apks = sys.argv[1:]
    if not apks:
        sys.exit(__doc__)
    text = open(os.path.join(ROOT, "THIRD_PARTY.md"), encoding="utf-8").read()
    low = text.lower()
    bad = 0
    for apk in apks:
        missing = check(apk, text, low)
        for m in missing:
            print(f"  {os.path.basename(apk)}: not in THIRD_PARTY.md: {m}", file=sys.stderr)
        bad += len(missing)
    if bad:
        sys.exit(f"check-third-party: {bad} shipped part(s) not named in THIRD_PARTY.md: add them (with licence and "
                 "notice) and run tools/make-licences.py")
    print("check-third-party: THIRD_PARTY.md names every native library, Python archive part and Rust crate")


if __name__ == "__main__":
    main()
