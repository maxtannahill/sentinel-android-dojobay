#!/usr/bin/env python3
"""Fail if an APK's dex, or the updater's sources, hold an update URL that
could bypass the onion mirror.

The in-app updater fetches only from the onion compiled into the app, over
Tor (spec section 5.4, ADR 0002). It builds every URL as "http://" + onion
host + a fixed path, so no full update URL is a string in the dex. A hit is:

- any string with an http(s):// URL that names an update file or path
  (UPDATE-NOTICE, RELEASE-BIP47-SIGNATURE, MESSAGE.txt, SHA256SUMS,
  /updates/stable, /releases/) on a host that isn't a v3 .onion
- any string naming the GitHub Releases API or a GitHub release download
  (api.github.com, /releases/download/, /releases/latest)

  python3 scripts/check-update-urls.py APK [APK...]
  python3 scripts/check-update-urls.py --sources DIR
  python3 scripts/check-update-urls.py --self-test
"""

from __future__ import annotations

import re
import sys
import tempfile
import zipfile
from pathlib import Path

URL = re.compile(rb"https?://([A-Za-z0-9.-]+)([^\s\"'<>]*)")
UPDATE_MARKERS = (b"UPDATE-NOTICE", b"RELEASE-BIP47-SIGNATURE", b"MESSAGE.txt", b"SHA256SUMS", b"/updates/stable", b"/releases/")
GITHUB = (b"api.github.com", b"/releases/download/", b"/releases/latest")
ONION = re.compile(rb"[a-z2-7]{56}\.onion")
STRINGS = re.compile(rb"[\x20-\x7e]{6,}")


def hits_in(data: bytes) -> list[str]:
    found = []
    for s in STRINGS.findall(data):
        if any(g in s for g in GITHUB):
            found.append(s.decode("ascii", "replace")[:120])
            continue
        for m in URL.finditer(s):
            host, rest = m.group(1), m.group(2)
            if any(k in rest for k in UPDATE_MARKERS) and not ONION.fullmatch(host):
                found.append(s.decode("ascii", "replace")[:120])
                break
    return found


def check_apk(path: Path) -> list[str]:
    out = []
    with zipfile.ZipFile(path) as z:
        dexes = [n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n)]
        if not dexes:
            return ["%s: no classes*.dex" % path]
        for n in dexes:
            out += ["%s!%s: %s" % (path.name, n, h) for h in hits_in(z.read(n))]
    return out


def check_sources(d: Path) -> list[str]:
    out = []
    for f in sorted(d.rglob("*.kt")):
        out += ["%s: %s" % (f.name, h) for h in hits_in(f.read_bytes())]
    return out


def self_test() -> int:
    good = b'"http://" + host + "/updates/stable/UPDATE-NOTICE.txt" https://github.com/Sentinel-Watch-OSP/sentinel-android'
    onion = b"http://" + b"a" * 56 + b".onion/releases/v6.1.0/MESSAGE.txt"
    bad = [
        b"https://github.com/Sentinel-Watch-OSP/sentinel-android/releases/download/v6.1.0/x.apk",
        b"https://api.github.com/repos/Sentinel-Watch-OSP/sentinel-android/releases",
        b"https://sentinel.example/updates/stable/UPDATE-NOTICE.txt",
        b"http://mirror.example.com/releases/v6.1.0/SHA256SUMS",
    ]
    ok = not hits_in(good) and not hits_in(onion) and all(hits_in(b) for b in bad)
    with tempfile.TemporaryDirectory() as t:
        apk = Path(t) / "a.apk"
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("classes.dex", b"\x00" + bad[2] + b"\x00")
        ok = ok and bool(check_apk(apk))
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("classes.dex", b"\x00" + good + b"\x00")
        ok = ok and not check_apk(apk)
    print("self-test ok" if ok else "self-test FAILED")
    return 0 if ok else 1


def main(argv: list[str]) -> int:
    if argv == ["--self-test"]:
        return self_test()
    if len(argv) == 2 and argv[0] == "--sources":
        hits = check_sources(Path(argv[1]))
    elif argv:
        hits = [h for a in argv for h in check_apk(Path(a))]
    else:
        print(__doc__)
        return 2
    for h in hits:
        print("update URL outside the onion mirror: " + h)
    if not hits:
        print("No update URL outside the onion mirror.")
    return 1 if hits else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
