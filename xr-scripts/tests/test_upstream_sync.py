"""Tests of upstream_sync.py: version rules, and find / merge in a small throwaway repo.

  python3 -m unittest discover -s xr-scripts/tests -p test_upstream_sync.py
"""
import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import upstream_sync as sync


class Versions(unittest.TestCase):
    # Same list as XrVersionTest.kt (the app's updater).
    ASCENDING = ["1.1.0-xr-9.99.99", "1.2.0-beta-xr-3.0", "1.2.0-beta.9", "1.2.0-beta.9-xr-1.0", "1.2.0-beta.10-xr-1.0",
                 "1.2.0-beta.10-xr-1.0.1", "1.2.0-beta.10-xr-1.1", "1.2.0-beta.10-xr-1.2", "1.2.0-beta.10-xr-1.10",
                 "1.2.0-beta.10-xr-2.0", "1.2.0-beta.11-xr-1.1", "1.2.0-rc.1-xr-1.1", "1.2.0-xr-1.1", "1.2.0-xr-1.10",
                 "1.2.1-beta.1-xr-1.0", "1.2.1-xr-1.0", "1.10.0-beta.1-xr-1.0"]

    def test_order(self):
        self.assertEqual(sorted(reversed(self.ASCENDING), key=sync.version_key), self.ASCENDING)

    def test_other_names_are_refused(self):
        for name in ("nightly", "1.2.0-xr-1", "1.2.0-xr-1.100", "1.2.0-xr-1.0-xr-1.1", "1.2.0;ls", "v1.2.0"):
            self.assertIsNone(sync.version_key(name), name)

    def test_code_always_rises(self):
        codes = [sync.our_code(*x) for x in ((1088, "1.0"), (1088, "1.0.1"), (1088, "1.1"), (1088, "1.10"), (1088, "2.0"),
                                             (1088, "9.99.99"), (1089, "1.0"), (1089, "1.1"), (20999, "9.99.99"))]
        self.assertEqual(codes[0], 108810000)
        self.assertEqual(codes, sorted(set(codes)))
        self.assertLess(codes[-1], 2100000000)


class Repo(unittest.TestCase):
    """upstream: 1.2.0-beta.9 - beta.10 - beta.11 (edits the line our branch edited); xr: our commit on beta.9."""

    def git(self, *args):
        return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout.strip()

    def commit(self, message, tag=None, **files):
        for path, text in files.items():
            path = {"gradle": sync.GRADLE, "version": sync.XR_VERSION_FILE, "code": "app/Code.kt"}[path]
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write(text)
        self.git("add", "-A")
        self.git("commit", "-qm", message)
        if tag:
            self.git("tag", tag)

    @staticmethod
    def gradle(beta):
        return f'    versionCode = {1079 + beta}\n    versionName = "1.2.0-beta.{beta}"\n'

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(folder.name)
        self.git("init", "-qb", "upstream")
        for key, value in (("user.name", "t"), ("user.email", "t@example.invalid"), ("commit.gpgsign", "false"),
                           ("tag.gpgsign", "false"), ("core.hooksPath", "/dev/null")):
            self.git("config", key, value)
        self.commit("b9", "1.2.0-beta.9", gradle=self.gradle(9), code="a\n")
        self.git("switch", "-qc", "xr")
        self.commit("ours", version="# text\nxrVersion=1.0\n", code="a // NuvioXR H5\n")
        self.git("switch", "-q", "upstream")
        self.commit("b10", "1.2.0-beta.10", gradle=self.gradle(10))
        self.commit("b11", "1.2.0-beta.11", gradle=self.gradle(11), code="b\n")
        self.git("switch", "-q", "xr")

    def run_command(self, *argv):
        out, err = io.StringIO(), io.StringIO()
        old, sys.argv = sys.argv, ["upstream_sync.py", *argv]
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                status = sync.main()
        finally:
            sys.argv = old
        return status, dict(line.split("=", 1) for line in out.getvalue().splitlines() if "=" in line), err.getvalue()

    def find(self, *args, upstream=("1.2.0-beta.9", "1.2.0-beta.10", "1.1.1")):
        with open(os.path.join(".git", "releases.json"), "w") as f:
            json.dump([{"tag_name": t, "prerelease": "-" in t} for t in upstream] + [{"tag_name": "9.0.0", "draft": True}], f)
        return self.run_command("find", "--releases", f.name, *args)[1]

    def test_nothing_is_built_by_schedule_before_the_first_release(self):
        self.assertEqual(self.find("--scheduled")["skip"], "true")
        self.assertEqual(self.find()["skip"], "false")

    def test_new_upstream_release_keeps_our_version(self):
        self.git("tag", "1.2.0-beta.9-xr-1.0")
        found = self.find("--scheduled")
        self.assertEqual((found["version"], found["upstream_tag"], found["skip"]), ("1.2.0-beta.10-xr-1.0", "1.2.0-beta.10", "false"))
        self.git("tag", "1.2.0-beta.10-xr-1.0")
        self.assertEqual(self.find("--scheduled")["skip"], "true")

    def test_hotfix_raised_in_the_code_waits_for_upstream_or_a_hand(self):
        self.git("tag", "1.2.0-beta.9-xr-1.0")
        self.commit("fix", version="# text\nxrVersion=1.0.1\n")
        only9 = ("1.2.0-beta.9",)
        self.assertEqual(self.find("--scheduled", upstream=only9)["skip"], "true")
        found = self.find(upstream=only9)
        self.assertEqual((found["version"], found["skip"]), ("1.2.0-beta.9-xr-1.0.1", "false"))
        self.assertEqual(self.find("--scheduled")["version"], "1.2.0-beta.10-xr-1.0.1")
        self.git("tag", "1.2.0-beta.9-xr-1.0.1")
        with self.assertRaises(SystemExit):  # by hand, a run that would do nothing is red
            self.find(upstream=only9)

    def test_stable_track_ignores_betas(self):
        found = self.find("--scheduled", "--track", "stable")
        self.assertEqual((found["upstream_tag"], found["skip"]), ("1.1.1", "true"))  # older than the branch
        self.git("tag", "1.2.0-beta.9-xr-1.0")
        self.assertEqual(self.find("--scheduled", "--ignore", "1.2.0-beta.11 1.2.0-beta.10")["skip"], "true")

    def test_version_given_by_hand_is_kept_while_the_branch_is_behind(self):
        self.git("tag", "1.2.0-beta.9-xr-1.1")  # the file still says 1.0
        self.assertEqual(self.find("--scheduled")["version"], "1.2.0-beta.10-xr-1.1")

    def test_hotfix_beside_an_unwanted_draft_stays_on_the_branch_s_upstream_release(self):
        self.git("tag", "1.2.0-beta.9-xr-1.0")
        self.git("tag", "1.2.0-beta.10-xr-1.0")
        self.commit("fix", version="# text\nxrVersion=1.0.1\n")
        self.assertEqual(self.find()["version"], "1.2.0-beta.9-xr-1.0.1")

    def test_own_release(self):
        self.git("tag", "1.2.0-beta.9-xr-1.0")
        self.assertEqual(self.find("--xr-version", "1.1")["version"], "1.2.0-beta.9-xr-1.1")
        self.assertEqual(self.find("--xr-version", "1.1", "--tag", "1.2.0-beta.10")["version"], "1.2.0-beta.10-xr-1.1")
        for bad in ("1.0", "0.9", "1", "1.1;ls"):
            with self.assertRaises(SystemExit, msg=bad):
                self.find("--xr-version", bad)
        with self.assertRaises(SystemExit):
            self.find("--tag", "1.2.0-beta.12")
        self.git("tag", "1.2.0-beta.9-xr-1.1")  # not merged into the branch yet; the older version in the code stays unreleased
        self.assertEqual(self.find("--scheduled", upstream=("1.2.0-beta.9",))["skip"], "true")

    def test_merge(self):
        before = self.git("rev-parse", "HEAD")
        status, out, _ = self.run_command("merge", "1.2.0-beta.10", "--xr-version", "1.0")
        self.assertEqual((status, out["merged"]), (0, "new"))
        commit = out["commit"]
        self.assertEqual(self.git("rev-parse", f"{commit}^1", f"{commit}^2").split(), [before, self.git("rev-parse", "1.2.0-beta.10")])
        self.assertEqual(sync.gradle_version(commit), ("1.2.0-beta.10", 1089))
        self.assertEqual(sync.xr_version(commit), "1.0")
        self.assertEqual((self.git("rev-parse", "HEAD"), self.git("status", "--porcelain")), (before, ""))

    def test_merge_with_our_new_version(self):
        for upstream, parents in (("1.2.0-beta.9", 1), ("1.2.0-beta.10", 2)):
            commit = self.run_command("merge", upstream, "--xr-version", "1.1")[1]["commit"]
            self.assertEqual(self.git("show", f"{commit}:{sync.XR_VERSION_FILE}"), "# text\nxrVersion=1.1")
            self.assertEqual(len(self.git("rev-list", "--parents", "-1", commit).split()) - 1, parents)
            self.assertEqual(self.git("diff", "--name-only", upstream if parents == 2 else "HEAD", commit).split(),
                             ["app/Code.kt", sync.XR_VERSION_FILE] if parents == 2 else [sync.XR_VERSION_FILE])

    def test_nothing_to_merge(self):
        out = self.run_command("merge", "1.2.0-beta.9", "--xr-version", "1.0")[1]
        self.assertEqual((out["merged"], out["commit"]), ("already", self.git("rev-parse", "HEAD")))

    def test_conflict_names_the_hook_and_changes_nothing(self):
        before = self.git("rev-parse", "HEAD")
        status, out, err = self.run_command("merge", "1.2.0-beta.11")
        self.assertEqual((status, out), (2, {"merged": "conflict"}))
        self.assertIn("`app/Code.kt` (our hooks: H5; 1 upstream commits)", err)
        self.assertEqual((self.git("rev-parse", "HEAD"), self.git("status", "--porcelain")), (before, ""))


if __name__ == "__main__":
    unittest.main()
