"""Tests for scripts/release_gate.py and scripts/release_hash_log.py.

  python3 -m unittest discover -s scripts/tests -p 'test_release_*.py'
"""

import hashlib
import json
import os
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

import release_gate as gate  # noqa: E402
import release_hash_log as hashlog  # noqa: E402

TAG = "v6.1.0"
GOOD = [
    "Sentinel_v6.1.0_production.apk",
    "sentinel-android-v6.1.0-source.zip",
    "SHA256SUMS",
    "MESSAGE.txt",
    "UPDATE-NOTICE.txt",
    "RELEASE-BIP47-SIGNATURE.maxtannahill.txt",
    "RELEASE-BIP47-SIGNATURE.tetragrammalol.txt",
    "UPDATE-NOTICE-BIP47-SIGNATURE.maxtannahill.txt",
    "UPDATE-NOTICE-BIP47-SIGNATURE.wanderingking.txt",
]


class TagTest(unittest.TestCase):
    def test_stable_tags(self):
        self.assertEqual(gate.parse_stable_tag("v6.1.0"), (6, 1, 0))
        self.assertEqual(gate.parse_stable_tag("v10.0.12"), (10, 0, 12))

    def test_refused_tags(self):
        for tag in ["V6.1.0", "v6.1.0-dojobay.1", "v6.1", "6.1.0", "v06.1.0", "v6.1.0 ", "", "master", "v6.1.0\n"]:
            with self.assertRaises(gate.GateError, msg=tag):
                gate.parse_stable_tag(tag)


class AssetNameTest(unittest.TestCase):
    def test_good_set(self):
        self.assertEqual(gate.check_asset_names(TAG, GOOD), [])

    def test_pgp_overlap_allowed(self):
        self.assertEqual(gate.check_asset_names(TAG, GOOD + ["SHA256SUMS.asc"]), [])

    def assertProblem(self, names, fragment):
        problems = gate.check_asset_names(TAG, names)
        self.assertTrue(any(fragment in p for p in problems), problems)

    def test_second_apk(self):
        self.assertProblem(GOOD + ["sentinel-staging-v6.1.0.apk"], "exactly one APK, found 2")

    def test_unsigned_apk_attached(self):
        self.assertProblem(GOOD + ["Sentinel_v6.1.0_production-unsigned.apk"], "exactly one APK")

    def test_uppercase_apk_extension_counts(self):
        self.assertProblem(GOOD + ["other.APK"], "exactly one APK")

    def test_no_apk(self):
        self.assertProblem([n for n in GOOD if not n.endswith(".apk")], "found 0")

    def test_apk_named_for_another_tag(self):
        names = [n for n in GOOD if not n.endswith(".apk")] + ["Sentinel_v6.0.9_production.apk"]
        self.assertProblem(names, "missing Sentinel_v6.1.0_production.apk")

    def test_missing_required(self):
        for name in ["SHA256SUMS", "MESSAGE.txt", "UPDATE-NOTICE.txt", "sentinel-android-v6.1.0-source.zip"]:
            self.assertProblem([n for n in GOOD if n != name], "missing " + name)

    def test_missing_signature_files(self):
        self.assertProblem([n for n in GOOD if not n.startswith("RELEASE-BIP47")], "no RELEASE-BIP47-SIGNATURE")
        self.assertProblem([n for n in GOOD if not n.startswith("UPDATE-NOTICE-BIP47")], "no UPDATE-NOTICE-BIP47-SIGNATURE")

    def test_unexpected(self):
        for extra in ["SHA256SUMS.txt", "notes.md", "RELEASE-BIP47-SIGNATURE.Max.txt", "RELEASE-BIP47-SIGNATURE..txt"]:
            self.assertProblem(GOOD + [extra], "unexpected asset " + extra)

    def test_unsafe_names(self):
        for bad in ["../MESSAGE.txt", ".hidden", "a b", "x/y"]:
            self.assertProblem(GOOD + [bad], "isn't a plain file name")


def release(tag=TAG, draft=True, prerelease=False, assets=None, rid=7):
    return {"id": rid, "tag_name": tag, "draft": draft, "prerelease": prerelease,
            "assets": assets if assets is not None else [
                {"id": 2, "name": "MESSAGE.txt", "size": 10, "digest": "sha256:aa", "updated_at": "t1"},
                {"id": 1, "name": "SHA256SUMS", "size": 20, "digest": None, "updated_at": "t1"}]}


class SelectTest(unittest.TestCase):
    def test_selects_the_draft(self):
        listing = [[release("v6.0.9", draft=False, rid=1)], [release()]]
        self.assertEqual(gate.select_release(TAG, listing)["id"], 7)

    def test_none(self):
        with self.assertRaisesRegex(gate.GateError, "no release"):
            gate.select_release(TAG, [[release("v6.0.9")]])

    def test_two(self):
        with self.assertRaisesRegex(gate.GateError, "2 releases"):
            gate.select_release(TAG, [[release(), release(rid=8)]])

    def test_published(self):
        with self.assertRaisesRegex(gate.GateError, "already published"):
            gate.select_release(TAG, [[release(draft=False)]])

    def test_prerelease(self):
        with self.assertRaisesRegex(gate.GateError, "pre-release"):
            gate.select_release(TAG, [[release(prerelease=True)]])

    def test_assets_listing(self):
        self.assertEqual(gate.release_assets(release()), [(2, "MESSAGE.txt"), (1, "SHA256SUMS")])
        with self.assertRaises(gate.GateError):
            gate.release_assets(release(assets=[{"id": 3, "name": "../x"}]))

    def test_digest_changes_with_assets(self):
        base = gate.assets_digest(release())
        self.assertEqual(base, gate.assets_digest(release()))
        changed = release()
        changed["assets"][0]["updated_at"] = "t2"
        self.assertNotEqual(base, gate.assets_digest(changed))
        added = release()
        added["assets"].append({"id": 3, "name": "x.apk", "size": 1})
        self.assertNotEqual(base, gate.assets_digest(added))
        other = release(rid=8)
        self.assertNotEqual(base, gate.assets_digest(other))

    def test_cli_select(self):
        with tempfile.TemporaryDirectory() as d:
            listing = os.path.join(d, "l.json")
            out = os.path.join(d, "r.json")
            with open(listing, "w") as f:
                json.dump([[release()]], f)
            self.assertEqual(gate.main(["select", "--tag", TAG, listing, out]), 0)
            self.assertEqual(gate.load_json(out)["id"], 7)
            self.assertEqual(gate.main(["select", "--tag", "v6.1.0-dojobay.1", listing, out]), 1)


def run(cmd, cwd):
    env = dict(os.environ, GIT_AUTHOR_NAME="T", GIT_AUTHOR_EMAIL="t@example.invalid",
               GIT_COMMITTER_NAME="T", GIT_COMMITTER_EMAIL="t@example.invalid", GIT_CONFIG_NOSYSTEM="1",
               HOME=cwd)
    return subprocess.run(cmd, cwd=cwd, env=env, check=True, stdout=subprocess.PIPE).stdout.decode().strip()


class GitRepo:
    def __init__(self, root):
        self.root = root
        run(["git", "init", "-q", "-b", "master"], root)

    def commit(self, files, tag=None):
        for path, content in files.items():
            full = os.path.join(self.root, path)
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w") as f:
                f.write(content)
        run(["git", "add", "-A"], self.root)
        run(["git", "commit", "-q", "--allow-empty", "-m", "c"], self.root)
        if tag:
            run(["git", "tag", "-a", "-m", tag, tag], self.root)
        return run(["git", "rev-parse", "HEAD"], self.root)


FAKE_TOOL = textwrap.dedent("""\
    import json, os, sys
    with open(os.environ["FAKE_TOOL_LOG"], "a") as f:
        f.write(json.dumps(sys.argv[1:]) + "\\n")
    sys.exit(int(os.environ.get("FAKE_TOOL_EXIT", "0")))
    """)


class CheckTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = self.tmp.name
        os.makedirs(os.path.join(d, "repo"))
        self.repo = GitRepo(os.path.join(d, "repo"))
        self.assets = os.path.join(d, "assets")
        os.makedirs(self.assets)
        self.tool = os.path.join(d, "tool.py")
        with open(self.tool, "w") as f:
            f.write(FAKE_TOOL)
        self.log = os.path.join(d, "tool.log")
        os.environ["FAKE_TOOL_LOG"] = self.log
        os.environ.pop("FAKE_TOOL_EXIT", None)

    def write_assets(self, commit, tag=TAG, notice_tag=None):
        for name in GOOD:
            with open(os.path.join(self.assets, name), "w") as f:
                f.write("x")
        with open(os.path.join(self.assets, "MESSAGE.txt"), "w") as f:
            f.write("Sentinel release attestation\nTag: %s\nCommit: %s" % (tag, commit))
        with open(os.path.join(self.assets, "UPDATE-NOTICE.txt"), "w") as f:
            f.write("Sentinel update notice\nTag: %s\nCommit: %s" % (notice_tag or tag, commit))

    def calls(self):
        if not os.path.exists(self.log):
            return []
        with open(self.log) as f:
            return [json.loads(line) for line in f]

    def check(self, extra=()):
        gate.check(TAG, self.assets, self.repo.root, self.tool, False, list(extra))

    def test_same_list_verifies_once_then_prepares(self):
        self.repo.commit({"docs/release-signers.md": "list A"}, tag="v6.0.1")
        commit = self.repo.commit({"app.txt": "1"}, tag=TAG)
        self.write_assets(commit)
        self.check(["--now", "2027-01-01T00:00:00Z"])
        calls = self.calls()
        self.assertEqual(len(calls), 2)
        self.assertEqual(calls[0][:2], ["verify", self.assets])
        self.assertIn("--signers", calls[0])
        self.assertNotIn("--prepare", calls[0])
        self.assertEqual(calls[0][-2:], ["--now", "2027-01-01T00:00:00Z"])
        self.assertIn("--prepare", calls[1])
        self.assertEqual(calls[1][calls[1].index("--git-dir") + 1], self.repo.root)

    def test_changed_list_also_checks_previous_list(self):
        self.repo.commit({"docs/release-signers.md": "list A"}, tag="v6.0.1")
        self.repo.commit({"docs/release-signers.md": "list B"}, tag="v6.0.2-dojobay.1")
        commit = self.repo.commit({"docs/release-signers.md": "list C"}, tag=TAG)
        self.write_assets(commit)
        self.check()
        calls = self.calls()
        self.assertEqual(len(calls), 3)
        lists = [os.path.basename(c[c.index("--signers") + 1]) for c in calls[:2]]
        self.assertEqual(lists, ["signers-v6.1.0.md", "signers-v6.0.1.md"])

    def test_previous_tag_ignores_newer_rc_and_capital_v(self):
        self.repo.commit({"docs/release-signers.md": "A"}, tag="V6.0.0")
        self.repo.commit({"docs/release-signers.md": "A"}, tag="v6.0.5")
        self.repo.commit({"x": "1"}, tag="v6.0.9")
        self.repo.commit({"docs/release-signers.md": "B"}, tag=TAG)
        self.repo.commit({"docs/release-signers.md": "C"}, tag="v6.2.0")
        # v6.0.9 has the list from v6.0.5 in its tree, so it's the previous one.
        self.assertEqual(gate.previous_stable_tag_with_signers(self.repo.root, TAG), "v6.0.9")

    def test_first_release_with_a_list(self):
        self.repo.commit({"x": "1"}, tag="v6.0.1")
        commit = self.repo.commit({"docs/release-signers.md": "A"}, tag=TAG)
        self.assertIsNone(gate.previous_stable_tag_with_signers(self.repo.root, TAG))
        self.write_assets(commit)
        self.check()
        self.assertEqual(len(self.calls()), 2)

    def test_tag_without_list(self):
        commit = self.repo.commit({"x": "1"}, tag=TAG)
        self.write_assets(commit)
        with self.assertRaisesRegex(gate.GateError, "has no docs/release-signers.md"):
            self.check()

    def test_verify_failure_fails_gate(self):
        commit = self.repo.commit({"docs/release-signers.md": "A"}, tag=TAG)
        self.write_assets(commit)
        os.environ["FAKE_TOOL_EXIT"] = "1"
        with self.assertRaisesRegex(gate.GateError, "verify failed"):
            self.check()
        self.assertEqual(len(self.calls()), 1)

    def test_wrong_tag_in_documents(self):
        commit = self.repo.commit({"docs/release-signers.md": "A"}, tag=TAG)
        self.write_assets(commit, notice_tag="v6.0.9")
        with self.assertRaisesRegex(gate.GateError, "UPDATE-NOTICE.txt says Tag: v6.0.9"):
            self.check()
        self.assertEqual(self.calls(), [])

    def test_wrong_commit(self):
        self.repo.commit({"docs/release-signers.md": "A"}, tag=TAG)
        self.write_assets("0" * 40)
        with self.assertRaisesRegex(gate.GateError, "different commit"):
            self.check()

    def test_extra_apk_stops_before_verify(self):
        commit = self.repo.commit({"docs/release-signers.md": "A"}, tag=TAG)
        self.write_assets(commit)
        with open(os.path.join(self.assets, "sentinel-staging-v6.1.0.apk"), "w") as f:
            f.write("x")
        with self.assertRaisesRegex(gate.GateError, "exactly one APK"):
            self.check()
        self.assertEqual(self.calls(), [])

    def test_missing_tool(self):
        commit = self.repo.commit({"docs/release-signers.md": "A"}, tag=TAG)
        self.write_assets(commit)
        with self.assertRaisesRegex(gate.GateError, "release tool"):
            gate.check(TAG, self.assets, self.repo.root, os.path.join(self.tmp.name, "nope"), False, [])


H = "a" * 64
C = "b" * 40
LINE = "v6.1.0 %s apk=%s unsigned-apk=%s source-zip=%s SHA256SUMS=%s MESSAGE.txt=%s" % (C, H, H, H, H, H)


class HashLogTest(unittest.TestCase):
    def test_committed_log_is_valid(self):
        path = os.path.join(HERE, "..", "..", "RELEASES.sha256")
        with open(path, "rb") as f:
            self.assertEqual(hashlog.check_text(f.read()), [])

    def test_good(self):
        self.assertEqual(hashlog.check_text(("# c\n\n" + LINE + "\n").encode()), [])
        self.assertEqual(hashlog.check_text(b""), [])

    def bad(self, text, fragment):
        problems = hashlog.check_text(text.encode())
        self.assertTrue(any(fragment in p for p in problems), problems)

    def test_bad(self):
        self.bad(LINE, "no newline")
        self.bad(LINE + "\r\n", "CR")
        self.bad(LINE + "\n" + LINE.replace("v6.1.0", "V6.1.0") + "\n", "already on line 1")
        self.bad(LINE.replace("v6.1.0", "v6.1.0-dojobay.1") + "\n", "stable release tag")
        self.bad(LINE.replace(C, C[:-1]) + "\n", "commit hash")
        self.bad(LINE.replace("apk=" + H, "apk=" + H.upper(), 1) + "\n", "apk isn't")
        self.bad(LINE.replace("source-zip=", "zip=") + "\n", "expected source-zip")
        self.bad(LINE + " extra\n", "fields")
        self.bad(" " + LINE + "\n", "whitespace")

    def test_line(self):
        with tempfile.TemporaryDirectory() as d:
            paths = {}
            for name in ["apk", "zip", "sums", "msg"]:
                paths[name] = os.path.join(d, name)
                with open(paths[name], "wb") as f:
                    f.write(name.encode())
            line = hashlog.make_line(TAG, C, paths["apk"], H.upper(), paths["zip"], paths["sums"], paths["msg"])
            self.assertEqual(hashlog.check_text((line + "\n").encode()), [])
            self.assertIn("apk=" + hashlib.sha256(b"apk").hexdigest(), line)
            self.assertIn("unsigned-apk=" + H, line)
            with self.assertRaises(ValueError):
                hashlog.make_line(TAG, C, paths["apk"], "nothex", paths["zip"], paths["sums"], paths["msg"])


    def test_none_marker_for_historical_fields(self):
        for field in ["unsigned-apk=" + H, "source-zip=" + H, "SHA256SUMS=" + H, "MESSAGE.txt=" + H]:
            key = field.split("=")[0]
            line = LINE.replace("v6.1.0", "V6.0.0").replace(field, key + "=none", 1)
            self.assertEqual(hashlog.check_text((line + "\n").encode()), [], field)

    def test_none_marker_refused_for_apk(self):
        self.bad(LINE.replace("apk=" + H, "apk=none", 1) + "\n", "apk isn't")

    def test_other_markers_refused(self):
        for marker in ["None", "NONE", "-", "n/a", "missing", ""]:
            self.bad(LINE.replace("MESSAGE.txt=" + H, "MESSAGE.txt=" + marker) + "\n", "MESSAGE.txt isn't")

    def test_committed_log_has_v600(self):
        path = os.path.join(HERE, "..", "..", "RELEASES.sha256")
        with open(path, encoding="utf-8") as f:
            entries = [l for l in f.read().split("\n") if l and not l.startswith("#")]
        v600 = [l for l in entries if l.startswith("V6.0.0 ")]
        self.assertEqual(len(v600), 1)
        tag, commit, values = hashlog.parse_line(v600[0])
        self.assertEqual(commit, "de04d1d51d242e41610fb67e68b657fc6416ab2a")
        self.assertEqual(values["apk"], "535ecc6ad1a425fa8d077b33c87ecaa48a20b75d359ab0d1ee18328af6f77401")
        self.assertEqual(values["unsigned-apk"], "5e4080d2bba193b612b5145d9e0c12dad2391355c9b9c3efc213275b3ff977dc")
        self.assertEqual(values["source-zip"], "8cfe22e1b80f8bf38c670da1709cd6b9e569bb944734e2bf56b9aeaf196751ca")
        self.assertEqual(values["MESSAGE.txt"], "none")


if __name__ == "__main__":
    unittest.main()
