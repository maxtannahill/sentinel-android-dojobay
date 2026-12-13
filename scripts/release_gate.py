#!/usr/bin/env python3
"""Release gate: checks a draft GitHub release before it's published.

Used by .github/workflows/release-gate.yml. See docs/releasing.md.

  release_gate.py select --tag TAG RELEASES_JSON RELEASE_JSON
      Find the one draft release for TAG in a "gh api --paginate --slurp"
      listing and write it to RELEASE_JSON.
  release_gate.py assets RELEASE_JSON
      Print "<asset id> <asset name>" for each asset, after checking each name
      is a plain file name.
  release_gate.py digest RELEASE_JSON
      Print a sha256 over the release id and every asset's id, name, size,
      digest and update time, so the publish job can confirm nothing changed
      after the check.
  release_gate.py check --tag TAG --assets DIR [--git-dir DIR] [--tool PATH]
                        [--require-apksigner] [-- extra verify arguments]
      Check the asset set (exactly one APK, nothing unexpected), then run
      "sentinel-release verify" on it against the signer list in the tag and,
      if it differs, the signer list of the previous stable release, then
      "verify --prepare" against the tag.

Only the standard library is used.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

STABLE_TAG = re.compile(r"^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\Z")
SAFE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,199}\Z")
SIGNER_ID = r"[a-z0-9][a-z0-9-]{0,63}"
SIGNERS_PATH = "docs/release-signers.md"


class GateError(Exception):
    pass


def parse_stable_tag(tag):
    m = STABLE_TAG.match(tag or "")
    if not m:
        raise GateError(
            "'%s' isn't a stable release tag (expected v<major>.<minor>.<patch>; "
            "release candidates are pre-releases and don't go through the gate)" % tag)
    return tuple(int(x) for x in m.groups())


def expected_asset_rules(tag):
    """Returns (required names, optional names, patterns with a minimum count)."""
    required = {
        "Sentinel_%s_production.apk" % tag,
        "sentinel-android-%s-source.zip" % tag,
        "SHA256SUMS",
        "MESSAGE.txt",
        "UPDATE-NOTICE.txt",
    }
    # SHA256SUMS.asc may still be published during the PGP changeover.
    optional = {"SHA256SUMS.asc"}
    patterns = [
        (re.compile(r"^RELEASE-BIP47-SIGNATURE\.%s\.txt\Z" % SIGNER_ID), "RELEASE-BIP47-SIGNATURE.<id>.txt"),
        (re.compile(r"^UPDATE-NOTICE-BIP47-SIGNATURE\.%s\.txt\Z" % SIGNER_ID), "UPDATE-NOTICE-BIP47-SIGNATURE.<id>.txt"),
    ]
    return required, optional, patterns


def check_asset_names(tag, names):
    """Returns a list of problems with a release's asset names (empty if fine)."""
    problems = []
    names = list(names)
    for n in names:
        if not SAFE_NAME.match(n):
            problems.append("asset name %r isn't a plain file name" % n)
    if len(set(names)) != len(names):
        problems.append("duplicate asset names")
    apks = sorted(n for n in names if n.lower().endswith(".apk"))
    if len(apks) != 1:
        problems.append("expected exactly one APK, found %d: %s" % (len(apks), ", ".join(apks) or "none"))
    required, optional, patterns = expected_asset_rules(tag)
    for n in sorted(required - set(names)):
        problems.append("missing %s" % n)
    counts = {label: 0 for _, label in patterns}
    for n in names:
        if n in required or n in optional:
            continue
        for rx, label in patterns:
            if rx.match(n):
                counts[label] += 1
                break
        else:
            problems.append("unexpected asset %s" % n)
    for label, count in counts.items():
        if count == 0:
            problems.append("no %s files" % label)
    return problems


def load_json(path):
    with open(path, "rb") as f:
        return json.load(f)


def select_release(tag, listing):
    # "gh api --paginate --slurp" gives a list of pages, each a list.
    releases = []
    for page in listing:
        releases.extend(page if isinstance(page, list) else [page])
    matches = [r for r in releases if r.get("tag_name") == tag]
    if not matches:
        raise GateError("no release for %s (create the draft first)" % tag)
    if len(matches) > 1:
        raise GateError("%d releases use tag %s" % (len(matches), tag))
    release = matches[0]
    if not release.get("draft"):
        raise GateError("the release for %s is already published; the gate only checks drafts" % tag)
    if release.get("prerelease"):
        raise GateError("the draft for %s is marked as a pre-release" % tag)
    return release


def release_assets(release):
    out = []
    for a in release.get("assets", []):
        name = a.get("name", "")
        if not SAFE_NAME.match(name):
            raise GateError("asset name %r isn't a plain file name" % name)
        out.append((int(a["id"]), name))
    return out


def assets_digest(release):
    lines = ["release %s" % int(release["id"])]
    for a in sorted(release.get("assets", []), key=lambda a: int(a["id"])):
        lines.append("%d %s %d %s %s" % (int(a["id"]), a.get("name", ""), int(a.get("size", -1)),
                                         a.get("digest") or "-", a.get("updated_at") or "-"))
    return hashlib.sha256("\n".join(lines).encode("utf-8")).hexdigest()


def git(git_dir, *args):
    return subprocess.run(["git", "-C", git_dir] + list(args), check=True,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout


def git_file_at(git_dir, ref, path):
    """The file's bytes at ref, or None if it doesn't exist there."""
    r = subprocess.run(["git", "-C", git_dir, "show", "%s:%s" % (ref, path)],
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    return r.stdout if r.returncode == 0 else None


def previous_stable_tag_with_signers(git_dir, tag):
    """The highest stable v-tag below tag whose tree has a signer list, or None.

    Historical capital-V tags (V6.0.0 and earlier) predate the signer list."""
    current = parse_stable_tag(tag)
    candidates = []
    for line in git(git_dir, "tag", "--list", "v*").decode("utf-8").splitlines():
        m = STABLE_TAG.match(line.strip())
        if m:
            version = tuple(int(x) for x in m.groups())
            if version < current:
                candidates.append((version, line.strip()))
    for _, t in sorted(candidates, reverse=True):
        if git_file_at(git_dir, "refs/tags/%s" % t, SIGNERS_PATH) is not None:
            return t
    return None


def signer_lists(git_dir, tag, workdir):
    """[(label, path)] of signer lists the release must satisfy."""
    current = git_file_at(git_dir, "refs/tags/%s" % tag, SIGNERS_PATH)
    if current is None:
        raise GateError("%s has no %s" % (tag, SIGNERS_PATH))
    lists = []
    path = os.path.join(workdir, "signers-%s.md" % tag)
    with open(path, "wb") as f:
        f.write(current)
    lists.append(("signer list in %s" % tag, path))
    prev = previous_stable_tag_with_signers(git_dir, tag)
    if prev is not None:
        old = git_file_at(git_dir, "refs/tags/%s" % prev, SIGNERS_PATH)
        if old != current:
            # A release that changes the list is signed by the previous list,
            # because that's the list installed apps know.
            ppath = os.path.join(workdir, "signers-%s.md" % prev)
            with open(ppath, "wb") as f:
                f.write(old)
            lists.append(("signer list in previous release %s" % prev, ppath))
    return lists


def read_field(path, key):
    with open(path, "rb") as f:
        text = f.read().decode("utf-8")
    values = [line[len(key) + 2:] for line in text.split("\n") if line.startswith(key + ": ")]
    if len(values) != 1:
        raise GateError("%s doesn't have exactly one %s line" % (os.path.basename(path), key))
    return values[0]


def run_tool(tool, args):
    cmd = [sys.executable, tool] + args
    print("+ sentinel-release " + " ".join(args), flush=True)
    return subprocess.run(cmd).returncode


def check(tag, assets_dir, git_dir, tool, require_apksigner, extra):
    parse_stable_tag(tag)
    names = sorted(os.listdir(assets_dir))
    problems = check_asset_names(tag, names)
    if problems:
        raise GateError("asset check failed:\n  " + "\n  ".join(problems))
    print("Assets: " + ", ".join(names))
    for key in ("Tag",):
        for doc in ("MESSAGE.txt", "UPDATE-NOTICE.txt"):
            value = read_field(os.path.join(assets_dir, doc), key)
            if value != tag:
                raise GateError("%s says %s: %s, expected %s" % (doc, key, value, tag))
    commit = git(git_dir, "rev-parse", "refs/tags/%s^{commit}" % tag).decode().strip()
    if read_field(os.path.join(assets_dir, "MESSAGE.txt"), "Commit") != commit:
        raise GateError("MESSAGE.txt names a different commit from %s (%s)" % (tag, commit))
    if require_apksigner and shutil.which("apksigner") is None:
        raise GateError("apksigner isn't on PATH")
    if not os.path.isfile(tool):
        raise GateError("%s is missing (the release tool)" % tool)
    with tempfile.TemporaryDirectory() as work:
        for label, path in signer_lists(git_dir, tag, work):
            print("Checking against the %s" % label, flush=True)
            if run_tool(tool, ["verify", assets_dir, "--signers", path] + extra) != 0:
                raise GateError("verify failed against the %s" % label)
        print("Checking the source zip and commit against %s" % tag, flush=True)
        path = os.path.join(work, "signers-%s.md" % tag)
        if run_tool(tool, ["verify", assets_dir, "--prepare", "--git-dir", git_dir,
                           "--signers", path] + extra) != 0:
            raise GateError("verify --prepare failed")
    print("Release gate passed for %s (%s)" % (tag, commit))


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("select")
    s.add_argument("--tag", required=True)
    s.add_argument("listing")
    s.add_argument("output")
    a = sub.add_parser("assets")
    a.add_argument("release")
    d = sub.add_parser("digest")
    d.add_argument("release")
    c = sub.add_parser("check")
    c.add_argument("--tag", required=True)
    c.add_argument("--assets", required=True)
    c.add_argument("--git-dir", default=".")
    c.add_argument("--tool", default="tools/sentinel-release/sentinel-release")
    c.add_argument("--require-apksigner", action="store_true")
    c.add_argument("extra", nargs="*", help="extra arguments for verify, after --")
    args = p.parse_args(argv)
    try:
        if args.cmd == "select":
            parse_stable_tag(args.tag)
            release = select_release(args.tag, load_json(args.listing))
            with open(args.output, "w", encoding="utf-8") as f:
                json.dump(release, f)
        elif args.cmd == "assets":
            for asset_id, name in release_assets(load_json(args.release)):
                print("%d %s" % (asset_id, name))
        elif args.cmd == "digest":
            print(assets_digest(load_json(args.release)))
        else:
            check(args.tag, args.assets, args.git_dir, args.tool, args.require_apksigner, args.extra)
    except (GateError, subprocess.CalledProcessError) as e:
        print("error: %s" % e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
