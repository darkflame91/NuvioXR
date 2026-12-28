#!/usr/bin/env python3
"""NuvioXR (D127): fails when R8 renamed or removed fields of a class that is stored or sent by reflection.

Gson, Moshi without a generated adapter, and Jackson write a class's field names into files and requests. If R8 renames
them, the next release (other names) reads nulls from what this one stored. This looks up such classes in the sources
(typed reads: `X::class.java`, `TypeToken<...>`, `fromJson<...>`, `adapter<...>`; types of Retrofit interfaces), follows
their properties' types, and compares every one with R8's name map and the APK itself.

  check_stored_names.py --mapping app/build/outputs/mapping/xrRelease/mapping.txt --apk <release.apk> [--list]

Exit 0: all names kept. 1: some are not; keep them in app/src/xr/proguard-rules-xr.pro. 2: could not check.
"""
import argparse
import os
import re
import struct
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOURCES = ["app/src/main/java", "app/src/full/java", "app/src/xr/java"]
OURS = "com.nuvio."
GSON, MOSHI, JACKSON, RETROFIT = "gson", "moshi", "jackson", "retrofit"
MARKS = {GSON: "com.google.gson.", MOSHI: "com.squareup.moshi.", JACKSON: "com.fasterxml.jackson.", RETROFIT: "retrofit2.http."}

BUILT_IN = {"Any", "Array", "Boolean", "Byte", "Char", "Double", "Float", "Int", "List", "Long", "Map", "Pair", "Set", "Short", "String", "Unit"}


class Refused(Exception):
    pass


class Klass:
    def __init__(self, name, file):
        self.name, self.file, self.props, self.generated, self.enum = name, file, [], False, False


class File:
    def __init__(self, package, imports, text):
        self.package, self.imports, self.text = package, imports, text


def neutral(text):
    """The text without comments and string contents."""
    text = re.sub(r'""".*?"""', '""', text, flags=re.S)
    text = re.sub(r"'(\\.|[^'\\])[^']{0,5}'", "' '", text)
    text = re.sub(r'"(\\.|[^"\\\n])*"', '""', text)
    text = re.sub(r"/\*.*?\*/", " ", text, flags=re.S)
    return re.sub(r"//[^\n]*", " ", text)


def closing(text, start, pair="()"):
    depth = 0
    for i in range(start, len(text)):
        if text[i] == pair[0]:
            depth += 1
        elif text[i] == pair[1]:
            depth -= 1
            if depth == 0:
                return i
    return len(text)


def top_level(text):
    """Splits at commas outside of any bracket."""
    parts, depth, start = [], 0, 0
    for i, c in enumerate(text):
        if c in "(<[{":
            depth += 1
        elif c in ")]}" or (c == ">" and text[i - 1] != "-"):
            depth -= 1
        elif c == "," and depth == 0:
            parts.append(text[start:i])
            start = i + 1
    return parts + [text[start:]]


DECLARED = re.compile(r"((?:@[\w.]+(?:\([^)]*\))?\s+)*)((?:\w+\s+)*?)\b(class|interface|object)\s+([A-Z]\w*)")
PROPERTY = re.compile(r"((?:@[\w.:]+(?:\([^)]*\))?\s*)*)(?:(?:private|internal|protected|public|override|open)\s+)*"
                      r"(?:val|var)\s+`?(\w+)`?\s*:\s*(.+)", re.S)


def classes_of(package, text, path):
    """Every class declared in neutral Kotlin [text], with its constructor's properties as (name, type, serialised name)."""
    found, spans = [], []
    for m in DECLARED.finditer(text):
        i = m.end()
        while i < len(text) and text[i].isspace():
            i += 1
        if i < len(text) and text[i] == "<":
            i = closing(text, i, "<>") + 1
        head = re.compile(r"\s*(?:@\w+(?:\([^)]*\))?\s*)?(?:(?:private|internal|protected|public)\s+)?(?:constructor\s*)?\(").match(text, i)
        params = ""
        if head and m.group(3) == "class":
            end = closing(text, head.end() - 1)
            params, i = text[head.end():end], end + 1
        body = re.compile(r"[^{}=;]*?\{").match(text, i)
        between = text[i:body.end()] if body else ""
        has_body = body and not re.search(r"\n\s*(?:@|fun |val |var |private |internal |class |data |object |interface |enum |sealed )", between)
        outer = [n for n, a, b in spans if a < m.start() < b]
        name = ".".join(filter(None, [package, "$".join(outer + [m.group(4)])]))
        if has_body:
            spans.append((m.group(4), body.end() - 1, closing(text, body.end() - 1, "{}")))
        k = Klass(name, path)
        k.generated = "generateAdapter" in m.group(1) and "true" in m.group(1)
        k.enum = "enum" in m.group(2).split()
        for part in top_level(params):
            p = PROPERTY.match(part.strip())
            if p and "Transient" not in p.group(1):
                k.props.append((p.group(2), top_level(p.group(3).replace("=", ","))[0].strip(),
                                "SerializedName" in p.group(1) or "Json(" in p.group(1)))
        found.append(k)
    return found


def read_sources(root, sources):
    files, classes = {}, {}
    for source in sources:
        for folder, _, names in os.walk(os.path.join(root, source)):
            for name in names:
                if not name.endswith(".kt"):
                    continue
                path = os.path.join(folder, name)
                with open(path, encoding="utf-8") as f:
                    text = neutral(f.read())
                package = re.search(r"^\s*package\s+([\w.]+)", text, re.M)
                package = package.group(1) if package else ""
                imports = dict((i.rsplit(".", 1)[1], i) for i in re.findall(r"^\s*import\s+([\w.]+\.\w+)\s*$", text, re.M))
                files[path] = File(package, imports, text)
                for k in classes_of(package, text, path):
                    classes[k.name] = k
    return files, classes


class Index:
    def __init__(self, files, classes):
        self.files, self.classes, self.simple = files, classes, {}
        for name in classes:
            self.simple.setdefault(re.split(r"[.$]", name)[-1], []).append(name)

    def resolve(self, word, path, inside=None):
        """The project class that [word] (may be Outer.Inner) means in the file [path]."""
        file, parts = self.files[path], word.split(".")
        if word in BUILT_IN and word not in file.imports:
            return None
        tries = []
        while inside:
            tries.append(inside + "$" + "$".join(parts))
            inside = inside.rpartition("$")[0]
        if parts[0] in file.imports:
            full = file.imports[parts[0]]
            tries.append("$".join([full] + parts[1:]))
            outer = full.rpartition(".")  # import a.Outer.Inner
            tries.append("$".join([outer[0] + "$" + outer[2]] + parts[1:]))
        tries.append(file.package + "." + "$".join(parts))
        for t in tries:
            if t in self.classes:
                return t
        in_file = [n for n in self.simple.get(parts[-1], []) if self.classes[n].file == path]
        if len(in_file) == 1:
            return in_file[0]
        # Star imports: only when nothing else has this name. Nested classes need their outer one.
        everywhere = [n for n in self.simple.get(parts[-1], []) if len(parts) > 1 or "$" not in n]
        return everywhere[0] if len(everywhere) == 1 and parts[0] not in file.imports else None

    def words(self, text):
        return re.findall(r"\b[A-Z]\w*(?:\.[A-Z]\w*)*", text)


def bracketed(text, pattern):
    for m in re.finditer(pattern + r"\s*<", text):
        yield text[m.end():closing(text, m.end() - 1, "<>")]


def roots(index):
    """(class, library) of every typed use of a reflecting library."""
    found = set()
    for path, file in index.files.items():
        libs = [lib for lib, mark in MARKS.items() if mark in file.text]
        if not libs:
            continue
        typed = re.findall(r"\b([A-Z]\w*(?:\.[A-Z]\w*)*)::class\.java", file.text)
        for inner in bracketed(file.text, r"\b(?:TypeToken|fromJson|adapter|JsonAdapter|readValue)"):
            typed += index.words(inner)
        typed += re.findall(r"\btoJson\(\s*([A-Z]\w*)\(", file.text)
        if RETROFIT in libs:
            for call in re.finditer(r"\bfun\s+\w+\s*\(", file.text):
                end = closing(file.text, call.end() - 1)
                typed += index.words(file.text[call.end():end])
                typed += index.words(re.match(r"[^\n]*", file.text[end:]).group(0))
        for word in typed:
            name = index.resolve(word, path)
            if name and name.startswith(OURS):
                for lib in libs:
                    found.add((name, MOSHI if lib == RETROFIT else lib))
    return found


def stored(index):
    """Classes written by reflection: the roots and every project class their properties mention. name -> why."""
    todo = [(name, lib, "read in the sources") for name, lib in sorted(roots(index))]
    seen = {}
    while todo:
        name, lib, why = todo.pop()
        k = index.classes[name]
        if (name, lib) in seen or k.enum or (lib == MOSHI and k.generated):
            continue
        seen[(name, lib)] = why
        for prop, kind, _ in k.props:
            for word in index.words(kind):
                other = index.resolve(word, k.file, name)
                if other and other.startswith(OURS):
                    todo.append((other, lib, "%s of %s" % (prop, name)))
    result = {}
    for (name, lib), why in sorted(seen.items()):
        if index.classes[name].props:
            result.setdefault(name, "%s, %s" % (lib, why))
    return result


def read_mapping(path, wanted):
    """name -> (name in the APK, {field: new name}) for [wanted]."""
    found, fields = {}, None
    field = re.compile(r"^    [\w.$\[\]]+ ([\w$]+) -> ([\w$]+)$")
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line[0] not in " #\n":
                old, _, new = line.rstrip(":\n").partition(" -> ")
                fields = {} if old in wanted else None
                if fields is not None:
                    found[old] = (new, fields)
            elif fields is not None:
                m = field.match(line)
                if m:
                    fields[m.group(1)] = m.group(2)
    return found


def dex_fields(data, wanted):
    """class -> {instance field: type} for the [wanted] descriptors in one dex file."""
    def uint(at, n=1):
        return struct.unpack_from("<%dI" % n, data, at)

    def uleb(at):
        value = shift = 0
        while True:
            b = data[at]
            at += 1
            value |= (b & 0x7F) << shift
            if b < 0x80:
                return value, at
            shift += 7

    strings_n, strings_at, types_n, types_at = uint(0x38, 4)
    fields_n, fields_at = uint(0x50, 2)
    defs_n, defs_at = uint(0x60, 2)

    def string(i):
        at = uint(strings_at + 4 * i)[0]
        _, at = uleb(at)
        return data[at:data.index(b"\0", at)].decode("utf-8", "replace")

    def descriptor(i):
        return string(uint(types_at + 4 * i)[0])

    found = {}
    for d in range(defs_n):
        at = defs_at + 32 * d
        name = descriptor(uint(at)[0])
        if name not in wanted:
            continue
        fields = found[name] = {}
        at = uint(at + 24)[0]
        if at == 0:
            continue
        static_n, at = uleb(at)
        instance_n, at = uleb(at)
        _, at = uleb(at)
        _, at = uleb(at)
        for count, keep in ((static_n, False), (instance_n, True)):
            i = 0
            for _ in range(count):
                step, at = uleb(at)
                _, at = uleb(at)
                i += step
                if keep:
                    _, kind, text = struct.unpack_from("<HHI", data, fields_at + 8 * i)
                    fields[string(text)] = descriptor(kind)
    return found


def apk_fields(apk, wanted):
    found = {}
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if re.fullmatch(r"classes\d*\.dex", name):
                found.update(dex_fields(z.read(name), wanted))
    return found


def problems(index, names, mapping, fields):
    """One line per stored class whose field names are not those of the source. A class not in the APK is not used."""
    rows = []
    for name, why in names.items():
        new, renamed = mapping.get(name, (name, {}))
        in_apk = fields.get("L%s;" % new.replace(".", "/"))
        if in_apk is None:
            continue
        bad = []
        for prop, kind, annotated in index.classes[name].props:
            now = renamed.get(prop, prop)
            if annotated and now in in_apk:
                continue
            if now != prop:
                bad.append("%s is now %s" % (prop, now))
            elif prop not in in_apk:
                bad.append("%s is gone" % prop)
            elif in_apk[prop] == "I" and any(
                    index.classes[o].enum for o in filter(None, (index.resolve(w, index.classes[name].file, name) for w in index.words(kind)))):
                bad.append("%s is a number, not an enum" % prop)
        if bad:
            rows.append("%s (%s): %s" % (name, why, ", ".join(bad)))
    return rows


def check(mapping, apk, root=ROOT, sources=SOURCES, show=False):
    for path in (mapping, apk):
        if not os.path.isfile(path):
            raise Refused("no such file: %s" % path)
    index = Index(*read_sources(root, sources))
    names = stored(index)
    known = read_mapping(mapping, set(names))
    wanted = {"L%s;" % known.get(n, (n,))[0].replace(".", "/") for n in names}
    fields = apk_fields(apk, wanted)
    if len(names) < 20 or not fields:
        # The scan or the files don't fit any more: a silent pass would be worth nothing.
        raise Refused("only %d stored classes found in the sources, %d in the APK" % (len(names), len(fields)))
    if show:
        for name, why in names.items():
            there = "L%s;" % known.get(name, (name,))[0].replace(".", "/") in fields
            print("%s %s (%s)" % ("  " if there else "- ", name, why))
    return problems(index, names, known, fields), len(names)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--mapping", default=os.path.join(ROOT, "app/build/outputs/mapping/xrRelease/mapping.txt"))
    p.add_argument("--apk", required=True)
    p.add_argument("--list", action="store_true", help="also print the classes found ('-': not in the APK)")
    a = p.parse_args()
    try:
        rows, count = check(a.mapping, a.apk, show=a.list)
    except Refused as e:
        print("stored names: %s" % e, file=sys.stderr)
        return 2
    for row in rows:
        print("NOT KEPT %s" % row)
    print("stored names: %d classes, %d with changed fields" % (count, len(rows)))
    return 1 if rows else 0


if __name__ == "__main__":
    sys.exit(main())
