#!/usr/bin/env python3
"""RELEASES.sha256: the append-only hash log of published releases.

One line per stable release, appended through a pull request after the
release is published (docs/releasing.md):

  <tag> <commit> apk=<sha256> unsigned-apk=<sha256> source-zip=<sha256> SHA256SUMS=<sha256> MESSAGE.txt=<sha256>

apk is the signed APK as published, unsigned-apk the attested unsigned APK
from CI. For a release from before these files existed, a field may be
the marker none instead of a sha256. Lines starting with # are comments.

  release_hash_log.py check [RELEASES.sha256]
  release_hash_log.py line --tag TAG --commit SHA --apk FILE --unsigned-sha256 HEX
                           --source-zip FILE --sums FILE --message FILE
"""

import argparse
import hashlib
import re
import sys

TAG = re.compile(r"^[vV](0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\Z")
COMMIT = re.compile(r"^[0-9a-f]{40}\Z")
SHA256 = re.compile(r"^[0-9a-f]{64}\Z")
KEYS = ("apk", "unsigned-apk", "source-zip", "SHA256SUMS", "MESSAGE.txt")
# A historical release may lack a file, for example V6.0.0 has no MESSAGE.txt.
# none records that honestly. The published APK always has a hash.
NONE = "none"
NONE_ALLOWED = ("unsigned-apk", "source-zip", "SHA256SUMS", "MESSAGE.txt")


def parse_line(line):
    fields = line.split(" ")
    if len(fields) != 2 + len(KEYS):
        raise ValueError("expected %d space-separated fields" % (2 + len(KEYS)))
    tag, commit = fields[0], fields[1]
    if not TAG.match(tag):
        raise ValueError("%r isn't a stable release tag" % tag)
    if not COMMIT.match(commit):
        raise ValueError("%r isn't a full lowercase commit hash" % commit)
    values = {}
    for key, field in zip(KEYS, fields[2:]):
        k, sep, v = field.partition("=")
        if not sep or k != key:
            raise ValueError("expected %s=<sha256>, got %r" % (key, field))
        if v == NONE and key in NONE_ALLOWED:
            values[key] = v
            continue
        if not SHA256.match(v):
            raise ValueError("%s isn't a lowercase sha256 or none" % key)
        values[key] = v
    return tag, commit, values


def check_text(data):
    """Returns a list of problems (empty if the log is well formed)."""
    problems = []
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return ["not UTF-8"]
    if "\r" in text:
        problems.append("CR line endings")
    if text and not text.endswith("\n"):
        problems.append("no newline at the end of the file")
    seen = {}
    for n, line in enumerate(text.split("\n")[:-1] if text.endswith("\n") else text.split("\n"), 1):
        if line == "" or line.startswith("#"):
            continue
        if line != line.strip():
            problems.append("line %d: leading or trailing whitespace" % n)
            continue
        try:
            tag, _, _ = parse_line(line)
        except ValueError as e:
            problems.append("line %d: %s" % (n, e))
            continue
        if tag.lower() in seen:
            problems.append("line %d: %s is already on line %d" % (n, tag, seen[tag.lower()]))
        else:
            seen[tag.lower()] = n
    return problems


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def make_line(tag, commit, apk, unsigned_sha256, source_zip, sums, message):
    line = "%s %s apk=%s unsigned-apk=%s source-zip=%s SHA256SUMS=%s MESSAGE.txt=%s" % (
        tag, commit, sha256_file(apk), unsigned_sha256.lower(), sha256_file(source_zip),
        sha256_file(sums), sha256_file(message))
    parse_line(line)
    return line


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("check")
    c.add_argument("path", nargs="?", default="RELEASES.sha256")
    ln = sub.add_parser("line")
    for name in ("--tag", "--commit", "--apk", "--unsigned-sha256", "--source-zip", "--sums", "--message"):
        ln.add_argument(name, required=True)
    args = p.parse_args(argv)
    if args.cmd == "check":
        with open(args.path, "rb") as f:
            problems = check_text(f.read())
        for problem in problems:
            print("%s: %s" % (args.path, problem), file=sys.stderr)
        return 1 if problems else 0
    try:
        print(make_line(args.tag, args.commit, args.apk, args.unsigned_sha256,
                        args.source_zip, args.sums, args.message))
    except ValueError as e:
        print("error: %s" % e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
