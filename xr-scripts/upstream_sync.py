#!/usr/bin/env python3
"""Prepares NuvioXR releases, on a new upstream (NuvioMedia/NuvioTV) release or on our own. Used by
.github/workflows/xr-upstream-release.yml; every command also runs locally. Needs only git 2.40+ and Python 3.9+. Nothing
here pushes or publishes. Tests: python3 -m unittest discover -s xr-scripts/tests -p test_upstream_sync.py

  find     pick the upstream release and our version for it (<upstream>-xr-<xr version>, also the tag)
  merge    merge an upstream tag into our branch without touching the working tree, and set app/xr-version.properties;
           prints the commit or the conflicts
  risk     list what a clean merge may have broken anyway (Markdown)
  hooks    write or check xr-scripts/upstream_hooks.txt, the list of our lines in upstream-owned files
  tests    check JUnit results against xr-scripts/upstream_known_failures.txt (run the tests with -PxrAllTests: our builds
           leave the listed ones out, app/xr.gradle)
  apk      check the built APK's version and application ID, and that R8 kept the field names of stored classes
  notes    write the release notes (Markdown): our part from XR_CHANGELOG.md, then upstream's release texts, then source and
           SHA-256
  changelog  warn when xrVersion has no section in XR_CHANGELOG.md

Results that a workflow step needs are printed as key=value lines (append them to $GITHUB_OUTPUT).
Exit codes: 0 ok, 1 failed check or error, 2 merge conflict.
"""
import argparse
import collections
import glob
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import check_stored_names  # noqa: E402
REGISTER = os.path.join(HERE, "upstream_hooks.txt")
KNOWN_FAILURES = os.path.join(HERE, "upstream_known_failures.txt")
WATCH = os.path.join(HERE, "upstream_watch.txt")
GRADLE = "app/build.gradle.kts"
XR_VERSION_FILE = "app/xr-version.properties"
CHANGELOG = "XR_CHANGELOG.md"
UPSTREAM_REPO = "NuvioMedia/NuvioTV"
APPLICATION_ID = "com.nuvio.xr"

# Upstream tag names end up in shell commands, refs and file names, so only plain versions pass.
VERSION = re.compile(r"(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?")
# Our own version, as in app/xr.gradle.
XR_VERSION = re.compile(r"(\d)\.(\d{1,2})(?:\.(\d{1,2}))?")
# Files we own: everything else that contains a marker is an upstream file with a hook in it.
OURS = re.compile(
    r"^(xr-[^/]+/|app/xr[.-][a-z.]+$|app/src/(xr|testXr|androidTestXr)[^/]*/|app/src/[^/]+/java/com/nuvio/tv/xr/"
    r"|app/src/[^/]+/res/.*/strings_xr_|\.github/workflows/xr-)")
MARKER = re.compile(r"NuvioXR|com\.nuvio\.tv\.xr\.|\":xr-")
HOOK_ID = re.compile(r"\bH\d+[a-z]?\b")
NOTES_LIMIT = 120000  # characters; GitHub refuses a release text over 125000
NEAR = 15  # lines between an upstream change and a hook that still count as "next to it"


def git(*args, ok=(0,), text=None, env=None):
    r = subprocess.run(["git", *args], input=text, capture_output=True, text=True, errors="replace", env=env)
    if r.returncode not in ok:
        sys.exit(f"git {' '.join(args[:3])} failed: {r.stderr.strip()}")
    return r.stdout


def git_ok(*args):
    return subprocess.run(["git", *args], capture_output=True).returncode == 0


def show(ref, path):
    return git("show", f"{ref}:{path}") if git_ok("cat-file", "-e", f"{ref}:{path}") else ""


# --- versions -------------------------------------------------------------------------------------------------------

def xr_parts(version):
    m = XR_VERSION.fullmatch(version)
    return tuple(int(p or 0) for p in m.groups()) if m else None


def version_key(name):
    """Same order as VersionUtils.kt and XrVersion.kt in the app, so what we call newer is what the updater calls newer."""
    upstream, marker, ours = name.partition("-xr-")
    m = VERSION.fullmatch(upstream)
    xr = xr_parts(ours) if marker else ()
    if not m or xr is None:
        return None
    parts = [(0, int(p), "") if p.isdigit() else (1, 0, p) for p in m[4].split(".")] if m[4] else []
    return int(m[1]), int(m[2]), int(m[3]), 0 if m[4] else 1, parts, xr


def our_code(upstream_code, xr):
    """versionCode, as in app/xr.gradle: rises with a new upstream release and with a new version of ours."""
    major, minor, patch = xr_parts(xr)
    return upstream_code * 100000 + major * 10000 + minor * 100 + patch


def gradle_version(ref):
    text = show(ref, GRADLE)
    name = re.search(r'^\s*versionName\s*=\s*"([^"]+)"', text, re.M)
    code = re.search(r"^\s*versionCode\s*=\s*(\d+)", text, re.M)
    if not name or not code:
        sys.exit(f"No versionName/versionCode in {GRADLE} at {ref}")
    return name[1], int(code[1])


def xr_version(ref):
    m = re.search(r"^xrVersion=(.*)$", show(ref, XR_VERSION_FILE), re.M)
    if not m or not xr_parts(m[1].strip()):
        sys.exit(f"No usable xrVersion in {XR_VERSION_FILE} at {ref}")
    return m[1].strip()


def load_releases(path):
    """{tag: release} for the published releases with a usable name."""
    with open(path) as f:
        return {r["tag_name"]: r for r in json.load(f) if not r.get("draft") and version_key(r["tag_name"])}


def cmd_find(a):
    # "-xr-" is our marker; an upstream tag with it could not be told from ours.
    usable = {t: not (r.get("prerelease") or "-" in t) for t, r in load_releases(a.releases).items() if "-xr-" not in t}
    current, _ = gradle_version(a.ref)
    in_file = xr_version(a.ref)
    if a.xr_version and not xr_parts(a.xr_version):
        sys.exit(f"Our version must be like 1.1 or 1.1.2, not {a.xr_version}")
    # A tag of ours without a published release: annotated = a draft that waits for the maintainer, plain = a run that was
    # interrupted between its push and the release (see "publish" in upstream_ci.sh), so it is built again.
    published = [t for t in load_releases(a.own) if "-xr-" in t]
    waiting, unfinished = [], []
    for line in git("for-each-ref", "--format=%(refname:lstrip=2) %(objecttype)", "refs/tags/*-xr-*").splitlines():
        name, kind = line.split()
        if version_key(name) and name not in published:
            (waiting if kind == "tag" else unfinished).append(name)
    # A version given by hand is only in that draft's commit until it is published, so the file can be behind our tags.
    xr = a.xr_version or max([in_file, *(t.split("-xr-")[1] for t in published + waiting + unfinished)], key=xr_parts)
    # By hand: the upstream release the branch is on, unless another one is named, so that a hotfix never brings in upstream's
    # changes (or its conflicts).
    tag = a.tag or (current if not a.scheduled else
                    max((t for t, stable in usable.items() if (stable or a.track == "all") and t not in a.ignore.split()),
                        key=version_key, default=None))
    if tag not in usable:
        sys.exit(f"No usable upstream release ({tag or 'none found'})")
    version = f"{tag}-xr-{xr}"
    newest = max(published, key=version_key, default=None)
    skip, why = True, ""
    if version_key(tag) < version_key(current):
        why = f"the fork is on {current}, newer than upstream's {tag}"
    elif xr_parts(xr) < xr_parts(in_file):
        why = f"our version never goes down: {xr} is older than {in_file}"
    elif version in published:
        why = f"{version} exists already; for a hotfix raise xrVersion in {XR_VERSION_FILE}"
    elif version in waiting:
        why = f"{version} waits as a draft: publish it, or remove it with gh release delete {version} --cleanup-tag"
    elif newest and version_key(version) < version_key(newest):
        why = f"{newest} is newer than {version}"
    elif a.scheduled and version not in unfinished and any(t.startswith(f"{tag}-xr-") for t in published + waiting):
        why = f"{tag} has a release of ours already; {version} goes out with upstream's next one, or by hand"
    elif a.scheduled and version not in unfinished and not published:
        why = "no release of ours yet: start the first one by hand"
    else:
        skip, why = False, f"{version} is new (the fork is on {current}-xr-{in_file}, the last release is {newest or 'none'})"
        warn_without_changelog(a.ref, xr)
    if skip and not a.scheduled:
        sys.exit(why)
    print(f"upstream_tag={tag}\nxr_version={xr}\nversion={version}\n"
          f"skip={str(skip).lower()}\nreason={why}")


# --- merge ----------------------------------------------------------------------------------------------------------

def merge_tree(ours, theirs):
    """The merged tree, None on a conflict; the files in conflict; git's messages. A conflict can name no file at all."""
    # README.md is ours altogether (gitattributes): upstream's changes to its own are left out.
    r = subprocess.run(["git", "-c", "core.attributesFile=" + os.path.join(os.path.dirname(os.path.abspath(__file__)), "gitattributes"),
                        "-c", "merge.ours.driver=true", "merge-tree", "--write-tree", "--name-only", "--messages", ours, theirs],
                       capture_output=True, text=True)
    if r.returncode not in (0, 1):
        sys.exit(f"git merge-tree failed: {r.stderr.strip()}")
    names, _, messages = r.stdout.partition("\n\n")
    tree, *files = [x for x in names.split("\n") if x]
    return tree if r.returncode == 0 else None, files, messages


def with_xr_version(tree, version):
    """The tree with another version in app/xr-version.properties; index and working tree stay as they are."""
    text = re.sub(r"^xrVersion=.*$", f"xrVersion={version}", show(tree, XR_VERSION_FILE), flags=re.M)
    blob = git("hash-object", "-w", "--stdin", text=text).strip()
    with tempfile.TemporaryDirectory() as folder:
        env = {**os.environ, "GIT_INDEX_FILE": os.path.join(folder, "index")}
        git("read-tree", tree, env=env)
        git("update-index", "--cacheinfo", f"100644,{blob},{XR_VERSION_FILE}", env=env)
        return git("write-tree", env=env).strip()


def cmd_merge(a):
    name = a.name or a.upstream
    head = git("rev-parse", a.ref + "^{commit}").strip()
    tree, parents, steps = git("rev-parse", head + "^{tree}").strip(), ["-p", head], []
    if not git_ok("merge-base", "--is-ancestor", a.upstream, head):
        tree, conflicts, messages = merge_tree(head, a.upstream)
        if tree is None:
            base = git("merge-base", head, a.upstream).strip()
            print("merged=conflict")
            if not conflicts:
                print(messages.strip(), file=sys.stderr)
            for path in conflicts:
                ids = sorted(set(HOOK_ID.findall("\n".join(
                    line for line in show(head, path).split("\n") if MARKER.search(line)))), key=lambda h: (len(h), h))
                n = git("rev-list", "--count", f"{base}..{a.upstream}", "--", path).strip()
                print(f"- `{path}` (our hooks: {', '.join(ids) or 'none tagged'}; {n} upstream commits)", file=sys.stderr)
            return 2
        parents += ["-p", a.upstream]
        steps.append(f"Merge upstream release {name} into NuvioXR")
    if a.xr_version and a.xr_version != xr_version(head):
        tree = with_xr_version(tree, a.xr_version)
        steps.append(f"NuvioXR {a.xr_version}")
    if not steps:
        print(f"commit={head}\nmerged=already")
        return 0
    print(f"commit={git('commit-tree', tree, *parents, '-m', '; '.join(steps)).strip()}\nmerged=new")
    return 0


# --- what a clean merge can still break ------------------------------------------------------------------------------

def added_lines(old, new, path):
    """[(line number in new, text)] for the lines that new adds to path."""
    out, n = [], 0
    for line in git("diff", "-U0", "--no-ext-diff", old, new, "--", path).split("\n"):
        m = re.match(r"@@ -\S+ \+(\d+)", line)
        if m:
            n = int(m[1])
        elif line.startswith("+") and not line.startswith("+++"):
            out.append((n, line[1:]))
            n += 1
    return out


def changed_places(old, new, path):
    """Line numbers in new where old and new differ (a pure deletion counts as the line it followed)."""
    places = []
    for m in re.finditer(r"^@@ -\S+ \+(\d+)(?:,(\d+))? @@", git("diff", "-U0", old, new, "--", path), re.M):
        start, count = int(m[1]), int(m[2] or 1)
        places.extend(range(start, start + max(count, 1)))
    return places


def hook_files(ref):
    r = subprocess.run(["git", "grep", "-lE", r"NuvioXR|com\.nuvio\.tv\.xr\.|\":xr-", ref, "--", "app", "settings.gradle.kts",
                        "build.gradle.kts"], capture_output=True, text=True)
    return [p for p in (x.split(":", 1)[1] for x in r.stdout.split("\n") if x) if not OURS.match(p)]


def cmd_risk(a):
    merged = None
    if git_ok("merge-base", "--is-ancestor", a.upstream, a.ref):
        # Merged before (our own release, or a conflict settled by hand): compare with our last release instead.
        merged, last = a.ref, subprocess.run(["git", "describe", "--tags", "--abbrev=0", "--match", "*-xr-*", a.ref],
                                             capture_output=True, text=True).stdout.strip()
        if not last or git_ok("merge-base", "--is-ancestor", a.upstream, last):
            print(f"{a.name or a.upstream} is in our branch already; no earlier XR release to compare with.")
            return 0
        a.ref = last
    base = git("merge-base", a.ref, a.upstream).strip()
    merged = merged or merge_tree(a.ref, a.upstream)[0]
    if merged is None:
        print(f"{a.name or a.upstream} does not merge cleanly: settle the conflicts first (command merge lists them).")
        return 2
    touched = set(git("diff", "--name-only", base, a.upstream).split("\n"))
    out = []

    def section(title, rows):
        if rows:
            out.append(f"**{title}**\n" + "\n".join(f"- {r}" for r in rows) + "\n")

    duplicates, near = [], []
    override = re.compile(r"\boverride (?:suspend )?(?:fun|val|var) (\w+)")
    for path in hook_files(a.ref):
        if path not in touched:
            continue
        mine = {m[1] for _, t in added_lines(base, a.ref, path) for m in override.finditer(t)}
        theirs = {m[1] for _, t in added_lines(base, a.upstream, path) for m in override.finditer(t)}
        duplicates += [f"`{path}`: `{name}` is now overridden by us and by upstream" for name in sorted(mine & theirs)]
        places = changed_places(a.ref, merged, path)
        ids = collections.Counter()
        for i, line in enumerate(show(merged, path).split("\n"), 1):
            if MARKER.search(line) and any(abs(i - p) <= NEAR for p in places):
                ids.update(HOOK_ID.findall(line) or ["untagged"])
        if ids:
            near.append(f"`{path}`: {', '.join(sorted(ids, key=lambda h: (len(h), h)))}")
    section("Same member overridden twice (will not compile, or one of the two is lost)", duplicates)
    section(f"Upstream changed code within {NEAR} lines of a hook", near)

    sites = []
    for path in sorted(touched):
        if not path.startswith("app/src/main/") or not path.endswith(".kt") or OURS.match(path):
            continue
        for n, text in added_lines(base, a.upstream, path):
            if "LocalBringIntoViewSpec provides" in text:
                sites.append(f"`{path}:{n}`: scroll spec without the hover guard (H21)")
            elif "/player/" in path and re.search(r"(^|\s)(Dialog|Popup)\(", text):
                sites.append(f"`{path}:{n}`: new dialog, not in the headset panel (H48)")
    section("New upstream code that may need a hook", sites)
    section("New upstream workflows (Actions tab: disable what should not run in the fork)",
            [f"`{p}`" for p in git("diff", "--name-only", "--diff-filter=A", base, a.upstream, "--", ".github/workflows").split()])
    section("Prebuilt player libraries changed (we override and reflect into their classes)",
            [f"`{p}`" for p in sorted(touched) if p.startswith("app/libs/")])
    watched = []
    with open(WATCH) as f:
        for line in f:
            if line.strip() and not line.startswith("#"):
                path, _, why = line.strip().partition(" | ")
                if any(p == path or (path.endswith("/") and p.startswith(path)) for p in touched):
                    watched.append(f"`{path}`: {why}")
    section("Upstream files we depend on without a hook", watched)
    print("\n".join(out) if out else "Nothing found: upstream did not touch code near our hooks.")
    return 0


# --- hook register --------------------------------------------------------------------------------------------------

def hook_lines(ref):
    found = collections.Counter()
    for path in hook_files(ref):
        for line in show(ref, path).split("\n"):
            if MARKER.search(line):
                for hook in sorted(set(HOOK_ID.findall(line))) or ["-"]:
                    found[(path, hook)] += 1
    return found


def cmd_hooks(a):
    found = hook_lines(a.ref)
    if a.action == "generate":
        with open(REGISTER, "w") as f:
            f.write("# Our lines in upstream-owned files: path, hook ID (- = untagged), number of lines.\n"
                    "# Generated: python3 xr-scripts/upstream_sync.py hooks generate. Commit it together with a hook change.\n")
            for (path, hook), n in sorted(found.items()):
                f.write(f"{path}\t{hook}\t{n}\n")
        print(f"{len(found)} rows, {sum(found.values())} lines, {len({p for p, _ in found})} files")
        return 0
    expected = {}
    with open(REGISTER) as f:
        for line in f:
            if not line.startswith("#") and line.strip():
                path, hook, n = line.rstrip("\n").split("\t")
                expected[(path, hook)] = int(n)
    bad = [f"{p} {h}: {expected.get((p, h), 0)} lines expected, {found.get((p, h), 0)} found"
           for p, h in sorted(set(expected) | set(found)) if expected.get((p, h), 0) != found.get((p, h), 0)]
    print("\n".join(bad) if bad else f"All {sum(found.values())} hook lines in place.")
    return 1 if bad else 0


# --- build results --------------------------------------------------------------------------------------------------

def cmd_tests(a):
    with open(KNOWN_FAILURES) as f:
        known = {x.strip() for x in f if x.strip() and not x.startswith("#")}
    total, failed, ran = 0, set(), set()
    for folder in a.results:
        files = glob.glob(os.path.join(folder, "*.xml"))
        if not files:
            print(f"No test results in {folder}: the tests did not run.")
            return 1
        for path in files:
            for case in ET.parse(path).getroot().iter("testcase"):
                total += 1
                name = f"{case.get('classname')}#{case.get('name')}"
                ran.add(name)
                if case.find("failure") is not None or case.find("error") is not None:
                    failed.add(name)
    new = sorted(failed - known)
    print(f"{total} tests, {len(failed & known)} known upstream failures, {len(new)} new failures")
    for name in new:
        print(f"- {name}")
    if (known & ran) - failed:
        print("Known failures that pass now (remove them from the list): " + "; ".join(sorted((known & ran) - failed)))
    if known - ran:
        print("Listed tests that did not run (gone or renamed, or the tests ran without -PxrAllTests): "
              + "; ".join(sorted(known - ran)))
    if total < a.min:
        print(f"Only {total} tests ran, expected at least {a.min}.")
        return 1
    return 1 if new else 0


def cmd_apk(a):
    with open(a.metadata) as f:
        meta = json.load(f)
    _, upstream_code = gradle_version(a.ref)
    code = our_code(upstream_code, a.version.partition("-xr-")[2])
    bad = [] if meta["applicationId"] == APPLICATION_ID else [f"application ID {meta['applicationId']}"]
    for e in meta["elements"]:
        if e["versionName"] != a.version or e["versionCode"] != code:
            bad.append(f"{e['outputFile']}: {e['versionName']} ({e['versionCode']}), expected {a.version} ({code})")
    # Field names of stored classes. The name map lies beside the APKs in build/outputs.
    folder = os.path.dirname(os.path.abspath(a.metadata))
    mapping = os.path.join(folder, "../../../mapping/xrRelease/mapping.txt")
    try:
        bad += check_stored_names.check(mapping, os.path.join(folder, meta["elements"][0]["outputFile"]))[0]
    except check_stored_names.Refused as e:
        bad.append(f"stored names: {e}")
    print("\n".join(bad) if bad else f"{APPLICATION_ID} {a.version} ({code})")
    return 1 if bad else 0


# --- release notes --------------------------------------------------------------------------------------------------

def changelog(ref):
    """{version: text} from XR_CHANGELOG.md, in the file's order."""
    sections = re.findall(r"^## +(\S+)[^\n]*\n(.*?)(?=^## |\Z)", show(ref, CHANGELOG), re.M | re.S)
    return {version: text.strip() for version, text in sections if xr_parts(version)}


def warn_without_changelog(ref, version):
    if not changelog(ref).get(version):
        print(f"::warning file={CHANGELOG}::NuvioXR {version} has no section in {CHANGELOG}: its release notes will only "
              "link to the commits", file=sys.stderr)


def cmd_changelog(a):
    warn_without_changelog(a.ref, xr_version(a.ref))


# What to change in upstream's text, and before it what to step over: fenced code, code in a line, links. Nobody may be
# notified by our release, so a mention counts however it is written (HTML entity, backslash) and loses its @.
AT = r"(?:\\?@|&#0*64;|&#[xX]0*40;|&commat;)"
FOREIGN = re.compile(
    r"(?P<keep>^[ \t]*(?P<fence>`{3,}|~{3,})[^`\n]*\n.*?^[ \t]*(?P=fence)[`~]*[ \t]*$"
    r"|(?<![\\`])(?P<ticks>`+)(?!`)[^\n]*?(?<!`)(?P=ticks)(?!`)"
    r"|(?<![A-Za-z0-9])(?:https?://|www\.)[^\s<>()\[\]\"`|]+)"
    r"|(?P<comment><!--.*?(?:-->|\Z))"
    r"|(?P<heading>^\#{1,2}(?=[ \t]))"
    rf"|(?P<mention>(?<![A-Za-z0-9]){AT}+(?=[A-Za-z0-9&]))"
    r"|(?:(?<![A-Za-z0-9_&/#])\#|\b[Gg][Hh]-)(?P<issue>\d+)\b", re.M | re.S)


def neutral(text):
    """Upstream's release text, safe to show in our repo and below our headings."""
    def change(m):
        if m["keep"]:
            return m[0]
        if m["issue"]:
            return f"{UPSTREAM_REPO}#{m['issue']}"
        return "###" if m["heading"] else ""
    return FOREIGN.sub(change, text.replace("\r\n", "\n")).strip()


def cut(text, limit):
    """At most limit characters, whole lines."""
    return text if len(text) <= limit else text[:max(limit, 0)].rpartition("\n")[0]


def closed(text):
    """Ends a code block that is still open, so that it can't swallow what comes after it."""
    fence = ""
    for line in text.split("\n"):
        m = re.match(r"\s*(`{3,}|~{3,})([^`]*)$", line)
        if m and not fence:
            fence = m[1]
        elif m and m[1].startswith(fence) and not m[2].strip():
            fence = ""
    return f"{text}\n{fence}" if fence else text


def cmd_notes(a):
    tag, _, xr = a.version.partition("-xr-")
    releases, key = load_releases(a.releases), version_key(a.version)
    last = max((t for t in load_releases(a.own) if "-xr-" in t and version_key(t) < key), key=version_key, default=None)
    last_tag, _, last_xr = (last or "").partition("-xr-")
    ours, theirs = f"https://github.com/{a.repo}", f"https://github.com/{UPSTREAM_REPO}/releases"

    head = [f"NuvioXR {xr}, built on NuvioTV [{tag}]({theirs}/tag/{tag})."]
    if last and xr == last_xr:
        head.append(f"NuvioXR itself is unchanged since [{last}]({ours}/releases/tag/{last}). "
                    "This release was built and tested automatically, over the latest NuvioTV build.\n"
                    "Upstream NuvioTV release changelog follows.")
    else:
        sections = {v: text for v, text in changelog(a.ref).items()
                    if text and xr_parts(v) <= xr_parts(xr) and (not last or xr_parts(v) > xr_parts(last_xr))}
        if xr not in sections:
            link = f"{ours}/compare/{last}...{a.version}" if last else f"{ours}/commits/{a.version}"
            sections[xr] = f"All changes: [commits]({link})."
        head += [f"## NuvioXR {v}\n\n{sections[v]}" for v in sorted(sections, key=xr_parts, reverse=True)]
    if tag == last_tag:
        head.append(f"NuvioTV is the same as in [{last}]({ours}/releases/tag/{last}).")

    with open(a.apk, "rb") as f:
        sha256 = hashlib.sha256(f.read()).hexdigest()
    commit = git("rev-parse", a.ref + "^{commit}").strip()
    foot = (f"---\n\nSource of exactly this build: [{a.version}]({ours}/tree/{a.version}) (commit {commit}). "
            f"Licence: GPL-3.0. Where the source of each library in it comes from: "
            f"[notices]({ours}/blob/{a.version}/xr-licenses/NOTICE-NUVIOXR.md); the versions are in this build's source."
            f"\n\nSHA-256 of the APK: `{sha256}`")

    # The first release of ours names only the upstream release it is built on, not all of upstream's history.
    new = [t for t in releases if "-xr-" not in t and
           (version_key(last_tag) < version_key(t) <= version_key(tag) if last else t == tag)]
    room = NOTES_LIMIT - len("\n\n".join([*head, foot]))
    parts = []
    for t in sorted(new, key=version_key, reverse=True):
        title, body = f"## NuvioTV [{t}]({theirs}/tag/{t})\n\n", neutral(releases[t].get("body") or "") or "No release text."
        rest = f"The text is cut here. NuvioTV's releases in full: [{UPSTREAM_REPO}]({theirs})."
        room -= len(title) + len(rest) + 20  # 20: blank lines and the end of a cut code block
        short = cut(body, room)
        room -= len(short)
        parts.append(title + closed(short) + ("" if short == body else f"\n\n{rest}"))
        if short != body:
            break
    print("\n\n".join([*head, *parts, foot]))


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    s = p.add_subparsers(dest="command", required=True)
    c = s.add_parser("find")
    c.add_argument("--releases", required=True, help="JSON of GET /repos/NuvioMedia/NuvioTV/releases")
    c.add_argument("--own", required=True, help="JSON of our own repo's releases")
    c.add_argument("--ref", default="HEAD", help="our branch")
    c.add_argument("--track", choices=["all", "stable"], default="all")
    c.add_argument("--ignore", default="", help="upstream releases the schedule leaves out, separated by spaces")
    c.add_argument("--tag", default="", help="this upstream release instead of the newest")
    c.add_argument("--xr-version", default="", help="make our own release with this version instead of following upstream")
    c.add_argument("--scheduled", action="store_true", help="do nothing before our first release")
    c = s.add_parser("merge")
    c.add_argument("upstream", help="upstream ref")
    c.add_argument("--ref", default="HEAD")
    c.add_argument("--name", help="release name for the commit message")
    c.add_argument("--xr-version", default="", help="write this version into app/xr-version.properties")
    c = s.add_parser("risk")
    c.add_argument("upstream")
    c.add_argument("--name", help="release name for the text")
    c.add_argument("--ref", default="HEAD")
    c = s.add_parser("hooks")
    c.add_argument("action", choices=["generate", "check"])
    c.add_argument("--ref", default="HEAD")
    c = s.add_parser("tests")
    c.add_argument("results", nargs="+", help="folders with JUnit XML files")
    c.add_argument("--min", type=int, default=0)
    c = s.add_parser("apk")
    c.add_argument("metadata", help="output-metadata.json next to the APKs")
    c.add_argument("--version", required=True)
    c.add_argument("--ref", default="HEAD")
    c = s.add_parser("notes")
    c.add_argument("--version", required=True, help="<upstream>-xr-<xr version>")
    c.add_argument("--releases", required=True, help="JSON of upstream's releases")
    c.add_argument("--own", required=True, help="JSON of our own repo's releases")
    c.add_argument("--apk", required=True)
    c.add_argument("--repo", default="darkflame91/NuvioXR")
    c.add_argument("--ref", default="HEAD", help="the commit that was built")
    c = s.add_parser("changelog")
    c.add_argument("--ref", default="HEAD")
    a = p.parse_args()
    return globals()[f"cmd_{a.command}"](a) or 0


if __name__ == "__main__":
    sys.exit(main())
