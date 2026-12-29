"""Tests of upstream_sync.py: version rules, find / merge / notes in a small throwaway repo, and the clean-up of foreign text.

  python3 -m unittest discover -s xr-scripts/tests -p test_upstream_sync.py
"""
import argparse
import contextlib
import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import check_stored_names as names
import upstream_sync as sync


class StoredNames(unittest.TestCase):
    """Classes stored by reflection are found in the sources, and changed field names are reported."""
    SOURCES = {
        "Model.kt": """package com.nuvio.tv.model
            enum class Kind { A, B }
            data class Item(val id: String, val kind: Kind? = null, @Transient val skip: Int = 0)
            @JsonClass(generateAdapter = true)
            data class Sent(val name: String)
            data class Unused(val id: String)""",
        "Store.kt": """package com.nuvio.tv.store
            import com.google.gson.Gson
            import com.google.gson.reflect.TypeToken
            import com.nuvio.tv.model.Item
            class Store {  // Unused::class.java in a comment
                private data class Queued(val key: String, val items: Map<String, List<Item>> = emptyMap())
                private sealed interface State { data class Set(val value: String) : State }
                fun a() = gson.fromJson(json, Queued::class.java)
                fun b(): Set<String> = gson.fromJson(json, object : TypeToken<Set<String>>() {}.type)
            }""",
        "Api.kt": """package com.nuvio.tv.api
            import retrofit2.http.GET
            import com.nuvio.tv.model.Sent
            data class Plain(val token: String)
            interface Api { @GET("x") suspend fun load(@Query("a") a: String): Response<List<Plain>>
                @POST("y") suspend fun send(@Body body: Sent) }""",
    }
    QUEUED, ITEM = "com.nuvio.tv.store.Store$Queued", "com.nuvio.tv.model.Item"

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        for name, text in self.SOURCES.items():
            with open(os.path.join(folder.name, name), "w") as f:
                f.write(text)
        self.folder = folder.name
        self.index = names.Index(*names.read_sources(folder.name, ["."]))
        self.stored = names.stored(self.index)

    def rows(self, mapping, queued, item):
        path = os.path.join(self.folder, "mapping.txt")
        with open(path, "w") as f:
            f.write(mapping)
        known = names.read_mapping(path, set(self.stored))
        return names.problems(self.index, self.stored, known, {"La/a;": queued, "La/b;": item})

    def test_found(self):
        self.assertEqual(set(self.stored), {self.QUEUED, self.ITEM, "com.nuvio.tv.api.Plain"})

    def test_kept(self):
        self.assertEqual(self.rows(f"{self.QUEUED} -> a.a:\n{self.ITEM} -> a.b:\n",
                                   {"key": "S", "items": "M"}, {"id": "S", "kind": "La/c;"}), [])

    def test_renamed_removed_or_a_number(self):
        rows = self.rows(f"{self.QUEUED} -> a.a:\n    java.lang.String key -> a\n    1:1:void run() -> b\n{self.ITEM} -> a.b:\n",
                         {"a": "S", "items": "M"}, {"kind": "I"})
        self.assertEqual(len(rows), 2)
        self.assertIn("id is gone, kind is a number", rows[0])
        self.assertIn("key is now a", rows[1])

    def test_no_silent_pass(self):
        with self.assertRaises(names.Refused):
            names.check("no-such-file", "no-such-file")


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
            path = {"gradle": sync.GRADLE, "version": sync.XR_VERSION_FILE, "code": "app/Code.kt", "changelog": sync.CHANGELOG}[path]
            os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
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
        self.published = []

    def release(self, version):
        self.git("tag", version)
        self.published.append(version)

    def json(self, name, releases):
        path = os.path.join(".git", name)
        with open(path, "w") as f:
            json.dump(releases, f)
        return path

    def own(self):
        return self.json("own.json", [{"tag_name": t} for t in self.published] + [{"tag_name": "9.0.0-xr-1.0", "draft": True}])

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
        releases = self.json("releases.json", [{"tag_name": t, "prerelease": "-" in t} for t in upstream]
                             + [{"tag_name": "9.0.0", "draft": True}])
        status, out, self.warnings = self.run_command("find", "--releases", releases, "--own", self.own(), *args)
        return out

    def test_nothing_is_built_by_schedule_before_the_first_release(self):
        self.assertEqual(self.find("--scheduled")["skip"], "true")
        self.assertEqual(self.find()["skip"], "false")

    def test_new_upstream_release_keeps_our_version(self):
        self.release("1.2.0-beta.9-xr-1.0")
        found = self.find("--scheduled")
        self.assertEqual((found["version"], found["upstream_tag"], found["skip"]), ("1.2.0-beta.10-xr-1.0", "1.2.0-beta.10", "false"))
        self.release("1.2.0-beta.10-xr-1.0")
        self.assertEqual(self.find("--scheduled")["skip"], "true")

    def test_hotfix_raised_in_the_code_waits_for_upstream_or_a_hand(self):
        self.release("1.2.0-beta.9-xr-1.0")
        self.commit("fix", version="# text\nxrVersion=1.0.1\n")
        only9 = ("1.2.0-beta.9",)
        self.assertEqual(self.find("--scheduled", upstream=only9)["skip"], "true")
        found = self.find(upstream=only9)
        self.assertEqual((found["version"], found["skip"]), ("1.2.0-beta.9-xr-1.0.1", "false"))
        self.assertEqual(self.find("--scheduled")["version"], "1.2.0-beta.10-xr-1.0.1")
        self.release("1.2.0-beta.9-xr-1.0.1")
        with self.assertRaises(SystemExit):  # by hand, a run that would do nothing is red
            self.find(upstream=only9)

    def test_stable_track_ignores_betas(self):
        found = self.find("--scheduled", "--track", "stable")
        self.assertEqual((found["upstream_tag"], found["skip"]), ("1.1.1", "true"))  # older than the branch
        self.release("1.2.0-beta.9-xr-1.0")
        self.assertEqual(self.find("--scheduled", "--ignore", "1.2.0-beta.11 1.2.0-beta.10")["skip"], "true")

    def test_version_given_by_hand_is_kept_while_the_branch_is_behind(self):
        self.release("1.2.0-beta.9-xr-1.0")
        self.draft("1.2.0-beta.9-xr-1.1")  # the file still says 1.0
        self.assertEqual(self.find("--scheduled")["version"], "1.2.0-beta.10-xr-1.1")

    def draft(self, version):
        self.git("tag", "-a", "-m", "draft", version)

    def test_hotfix_beside_an_unwanted_draft_stays_on_the_branch_s_upstream_release(self):
        self.release("1.2.0-beta.9-xr-1.0")
        self.draft("1.2.0-beta.10-xr-1.0")
        self.commit("fix", version="# text\nxrVersion=1.0.1\n")
        self.assertEqual(self.find()["version"], "1.2.0-beta.9-xr-1.0.1")

    def test_draft_is_left_to_the_user(self):
        self.release("1.2.0-beta.9-xr-1.0")
        self.draft("1.2.0-beta.10-xr-1.0")
        found = self.find("--scheduled")
        self.assertEqual(found["skip"], "true")
        self.assertIn("waits as a draft", found["reason"])
        with self.assertRaises(SystemExit):
            self.find("--tag", "1.2.0-beta.10")
        self.assertEqual(self.find("--scheduled", upstream=("1.2.0-beta.11",))["version"], "1.2.0-beta.11-xr-1.0")

    def test_interrupted_release_is_built_again(self):
        self.git("tag", "1.2.0-beta.9-xr-1.0")  # pushed, but never published; also our first release
        only9 = ("1.2.0-beta.9",)
        self.assertEqual(self.find("--scheduled", upstream=only9)["skip"], "false")
        self.published.append("1.2.0-beta.9-xr-1.0")
        self.assertEqual(self.find("--scheduled", upstream=only9)["skip"], "true")
        self.commit("fix", version="# text\nxrVersion=1.0.1\n")
        self.git("tag", "1.2.0-beta.9-xr-1.0.1")  # a hotfix, which the schedule doesn't start by itself
        found = self.find("--scheduled", upstream=only9)
        self.assertEqual((found["version"], found["skip"]), ("1.2.0-beta.9-xr-1.0.1", "false"))

    def test_never_older_than_the_last_release(self):
        self.release("1.2.0-beta.10-xr-1.0")  # a published draft that the branch hasn't got yet
        with self.assertRaises(SystemExit):
            self.find("--xr-version", "1.1")

    def test_beta_is_a_prerelease(self):
        self.assertEqual(self.find()["prerelease"], "true")
        self.assertEqual(self.find("--tag", "1.2.0", upstream=("1.2.0",))["prerelease"], "false")

    def test_warning_without_a_changelog_section(self):
        self.assertEqual(self.find()["skip"], "false")
        self.assertIn("::warning", self.warnings)
        self.assertIn("::warning", self.run_command("changelog")[2])
        self.commit("log", changelog="## 1.0\n\n- First\n")
        self.find()
        self.assertEqual(self.warnings + self.run_command("changelog")[2], "")

    def notes(self, version, bodies=None):
        """bodies: {upstream tag: release text}"""
        bodies = bodies or {f"1.2.0-beta.{n}": f"Text of beta {n}" for n in (9, 10, 11)}
        releases = self.json("releases.json", [{"tag_name": t, "body": b} for t, b in bodies.items()]
                             + [{"tag_name": "1.2.0-beta.11", "draft": True, "body": "secret"}] * ("1.2.0-beta.11" not in bodies))
        with open(os.path.join(".git", "apk"), "wb") as f:
            f.write(b"apk")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            sync.cmd_notes(argparse.Namespace(version=version, releases=releases, own=self.own(), apk=f.name,
                                              repo="me/NuvioXR", ref="HEAD"))
        return out.getvalue()

    CHANGELOG = "<!-- ## how to -->\n# Changes\n\n## 1.2\n\n- Later\n\n## 1.1\n\n- Second\n\n## 1.0.1\n\n- Fix\n\n## 1.0\n\n- First\n"

    def assertOrder(self, text, *parts):
        places = [text.find(p) for p in parts]
        self.assertNotIn(-1, places, text)
        self.assertEqual(places, sorted(places), text)

    def test_notes_of_the_first_release(self):
        self.commit("log", changelog=self.CHANGELOG)
        text = self.notes("1.2.0-beta.10-xr-1.0")
        self.assertOrder(text, "NuvioXR 1.0, built on NuvioTV [1.2.0-beta.10](https://github.com/NuvioMedia/NuvioTV/releases/tag/1.2.0-beta.10)",
                         "## NuvioXR 1.0\n\n- First", "## NuvioTV [1.2.0-beta.10]", "Text of beta 10", "\n\n---\n\n",
                         "https://github.com/me/NuvioXR/tree/1.2.0-beta.10-xr-1.0", self.git("rev-parse", "HEAD"), "GPL-3.0",
                         hashlib.sha256(b"apk").hexdigest())
        for other in ("Second", "how to", "beta 9", "beta 11"):
            self.assertNotIn(other, text)
        self.assertIn("/blob/1.2.0-beta.10-xr-1.0/xr-licenses/NOTICE-NUVIOXR.md", text)

    def test_notes_when_only_upstream_moved(self):
        self.commit("log", changelog=self.CHANGELOG)
        self.release("1.2.0-beta.9-xr-1.0")
        text = self.notes("1.2.0-beta.11-xr-1.0")
        self.assertOrder(text, "NuvioXR itself is unchanged since [1.2.0-beta.9-xr-1.0]", "Text of beta 11", "Text of beta 10")
        self.assertNotIn("Text of beta 9", text)
        self.assertNotIn("- First", text)

    def test_notes_with_several_versions_of_ours(self):
        self.commit("log", changelog=self.CHANGELOG)
        self.release("1.2.0-beta.9-xr-1.0")
        text = self.notes("1.2.0-beta.10-xr-1.1")
        self.assertOrder(text, "## NuvioXR 1.1\n\n- Second", "## NuvioXR 1.0.1\n\n- Fix", "Text of beta 10")
        self.assertNotIn("- First", text)
        self.assertNotIn("- Later", text)

    def test_notes_of_a_hotfix(self):
        self.commit("log", changelog=self.CHANGELOG)
        self.release("1.2.0-beta.10-xr-1.0")
        text = self.notes("1.2.0-beta.10-xr-1.0.1")
        self.assertOrder(text, "[1.2.0-beta.10](https://github.com/NuvioMedia/", "- Fix",
                         "NuvioTV is the same as in [1.2.0-beta.10-xr-1.0](https://github.com/me/NuvioXR/releases/tag/")
        self.assertNotIn("Text of", text)

    def test_notes_without_a_changelog_section(self):
        self.assertIn("(https://github.com/me/NuvioXR/commits/1.2.0-beta.10-xr-1.0)", self.notes("1.2.0-beta.10-xr-1.0"))
        self.release("1.2.0-beta.9-xr-1.0")
        text = self.notes("1.2.0-beta.10-xr-1.1")
        self.assertIn("(https://github.com/me/NuvioXR/compare/1.2.0-beta.9-xr-1.0...1.2.0-beta.10-xr-1.1)", text)
        self.assertNotIn("unchanged", text)

    def test_long_notes_lose_upstream_s_oldest_text_first(self):
        self.commit("log", changelog=self.CHANGELOG)
        self.release("1.2.0-beta.9-xr-0.9")
        text = self.notes("1.2.0-beta.12-xr-1.0", {
            "1.2.0-beta.12": "newest\n" * 10000, "1.2.0-beta.11": "```\n" + "middle\n" * 10000, "1.2.0-beta.10": "oldest"})
        self.assertLessEqual(len(text), sync.NOTES_LIMIT + 1)
        self.assertGreater(len(text), sync.NOTES_LIMIT - 200)
        self.assertEqual((text.count("newest\n"), text.count("oldest")), (10000, 0))
        self.assertOrder(text, "- First", "newest", "middle\n```\n\nThe text is cut here.", "SHA-256")

    def test_own_release(self):
        self.release("1.2.0-beta.9-xr-1.0")
        self.assertEqual(self.find("--xr-version", "1.1")["version"], "1.2.0-beta.9-xr-1.1")
        self.assertEqual(self.find("--xr-version", "1.1", "--tag", "1.2.0-beta.10")["version"], "1.2.0-beta.10-xr-1.1")
        for bad in ("1.0", "0.9", "1", "1.1;ls"):
            with self.assertRaises(SystemExit, msg=bad):
                self.find("--xr-version", bad)
        with self.assertRaises(SystemExit):
            self.find("--tag", "1.2.0-beta.12")
        self.release("1.2.0-beta.9-xr-1.1")  # not merged into the branch yet; the older version in the code stays unreleased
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
        self.assertEqual(self.run_command("risk", "1.2.0-beta.11")[0], 2)
        self.assertEqual((self.git("rev-parse", "HEAD"), self.git("status", "--porcelain")), (before, ""))

    def test_conflict_without_a_file_is_one_too(self):
        # One side splits a folder in two, the other adds a file to it.
        self.git("switch", "-q", "upstream")
        os.makedirs("d")
        for n in range(4):
            with open(f"d/{n}", "w") as f:
                f.write(f"file {n}\n" * 20)
        self.git("add", "-A")
        self.git("commit", "-qm", "folder")
        self.git("switch", "-qc", "ours2")
        with open("d/new", "w") as f:
            f.write("new\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "new file")
        self.git("switch", "-q", "upstream")
        for n in range(4):
            os.makedirs("ab"[n % 2], exist_ok=True)
            self.git("mv", f"d/{n}", f"{'ab'[n % 2]}/{n}")
        self.git("commit", "-qm", "split")
        self.git("switch", "-q", "ours2")
        status, out, err = self.run_command("merge", "upstream")
        self.assertEqual((status, out), (2, {"merged": "conflict"}))
        self.assertIn("CONFLICT", err)


class ForeignText(unittest.TestCase):
    def check(self, *cases):
        for before, after in cases:
            self.assertEqual(sync.neutral(before), after)

    def test_mentions(self):
        self.check(("- Fix (@some-one, @other)", "- Fix (some-one, other)"), ("@a and *@b* _@c_ @@d", "a and *b* _c_ d"),
                   ("@org/team", "org/team"), ("&#64;a &#x40;b &commat;c \\@d", "a b c d"), ("a.@b", "a.b"))

    def test_what_only_looks_like_a_mention(self):
        for text in ("me@example.org", "https://example.org/@name/post", "[x](https://example.org/@name)", "at 5 @ home",
                     "`@Composable fun`", "``a ` @b``"):
            self.check((text, text))
        self.check(("https://example.org) @a", "https://example.org) a"), ("it\\`s @a `b`", "it\\`s a `b`"))

    def test_issue_numbers(self):
        full = "NuvioMedia/NuvioTV#12"
        self.check(("#12, (#12) gh-12", f"{full}, ({full}) {full}"), ("other/repo#12", "other/repo#12"),
                   ("color #1DA1F3", "color #1DA1F3"), ("https://example.org/a#12", "https://example.org/a#12"), ("`#12`", "`#12`"))

    def test_code_blocks_stay(self):
        block = "```kotlin\n@Test // #12\n# text\n```"
        self.check((f"@a\r\n{block}\r\n@b", f"a\n{block}\nb"), (f"  ~~~\n@a\n  ~~~~\n@b", "~~~\n@a\n  ~~~~\nb"))
        self.check(("```\n@never-closed", "```\nnever-closed"))
        self.assertEqual(sync.closed("```\nx"), "```\nx\n```")
        self.assertEqual(sync.closed(block), block)

    def test_headings_and_comments(self):
        self.check(("# A\n## B\n### C\n#### D", "### A\n### B\n### C\n#### D"), ("a<!-- b\nc -->d", "ad"), ("a <!-- open\nb", "a"))


if __name__ == "__main__":
    unittest.main()
