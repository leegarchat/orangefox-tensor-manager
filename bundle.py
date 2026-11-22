#!/usr/bin/env python3
"""Dump project sources into split text files (<= MAX_LINES lines each).

Block layout (never split across files):

    <path>
    <file code>

    <path>
    <file code>

Usage:
    python3 bundle.py [root_dir] [exclude_csv|+res|+all]
        default root_dir: app/src/main/java (.kt only, recursive, sorted)
            -> ./bundle_01.txt, ...
        +res also pulls text resources next to the code:
            app/src/main/res/values*/strings.xml,
            app/src/main/AndroidManifest.xml, app/build.gradle.kts
            -> ./bundle_res_01.txt, ...
        +all = +res plus repo-level text glue:
            settings.gradle.kts, gradle.properties
            (secrets like github.properties/*.jks are NEVER bundled)
            -> ./bundle_all_01.txt, ...
        exclude_csv: comma-separated substrings; any path containing
            one of them is skipped, e.g. "Test,Preview".
        Flags (+res/+all) and excludes may be mixed in either argument,
        e.g.: python3 bundle.py +res | python3 bundle.py . +all,Test
Output:
    ./bundle_*.txt (prefix depends on mode) in the current directory.
    Only this mode's own stale chunks are removed before writing.
    Only source text is ever walked; binaries/caches are never touched.
"""

import os
import re
import sys

ARGS = sys.argv[1:]
TOKENS = []
ROOT = None
for arg in ARGS:
    parts = arg.split(",")
    for p in parts:
        p = p.strip()
        if not p:
            continue
        if p in ("+res", "res"):
            TOKENS.append("+res")
        elif p in ("+all", "all"):
            TOKENS.append("+all")
        elif ROOT is None and not p.startswith("+") and (
            os.path.isdir(p) or "/" in p or p in (".", "app")
        ):
            ROOT = p
        else:
            TOKENS.append(p)

if ROOT is None:
    ROOT = "app/src/main/java"

MODE = "all" if "+all" in TOKENS else ("res" if "+res" in TOKENS else "kt")
EXCLUDE = [t for t in TOKENS if t not in ("+res", "+all")]
OUT_PREFIX = {"kt": "bundle_", "res": "bundle_res_", "all": "bundle_all_"}[MODE]
MAX_LINES = 5000

KT_EXTS = (".kt",)
RES_FILES = [
    "app/src/main/AndroidManifest.xml",
    "app/build.gradle.kts",
]
ROOT_GLUE_FILES = [
    "settings.gradle.kts",
    "gradle.properties",
]
# NEVER bundle secrets, even if asked explicitly: keys, tokens, keystores,
# local SDK paths and Google service files. github.properties holds the
# shipped GitHub token and must never leave the machine inside a bundle.
SECRET_NAMES = {"github.properties", "local.properties",
                "google-services.json", "google-services.xml"}
SECRET_SUFFIXES = (".jks", ".keystore", ".p12", ".pfx", ".key")
SECRET_DIRS = {"keystore", ".android", ".signing"}
# binaries/caches are never walked; belt-and-suspenders deny-list
BIN_SKIP = {".so", ".o", ".a", ".jar", ".dex", ".zip", ".apk", ".aab",
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bin",
            ".dat", ".ttf", ".otf", ".pyc"}
SKIP_DIRS = {"build", ".gradle", ".kotlin", "__pycache__", "weave_gen"}
TEXT_OK = KT_EXTS + (".xml", ".kts", ".properties", ".gradle", ".md")


def _is_secret(path):
    parts = path.replace("\\", "/").split("/")
    if any(p in SECRET_DIRS for p in parts[:-1]):
        return True
    name = parts[-1]
    if name in SECRET_NAMES:
        return True
    return name.lower().endswith(SECRET_SUFFIXES)


def _want(path):
    if _is_secret(path):
        return False
    if any(e in path for e in EXCLUDE):
        return False
    if os.path.splitext(path)[1].lower() in BIN_SKIP:
        return False
    if MODE == "kt":
        return path.endswith(KT_EXTS)
    return path.endswith(TEXT_OK)


def collect(root):
    found = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        for name in sorted(filenames):
            if name.endswith(".pyc"):
                continue
            full = os.path.join(dirpath, name)
            if not _want(full):
                continue
            found.append(full)
    return sorted(found)


def collect_res_values():
    found = []
    base = os.path.join("app", "src", "main", "res")
    if not os.path.isdir(base):
        return found
    for name in sorted(os.listdir(base)):
        if not name.startswith("values"):
            continue
        strings = os.path.join(base, name, "strings.xml")
        if os.path.isfile(strings) and _want(strings):
            found.append(strings)
    return sorted(found)


def collect_all():
    if MODE == "kt":
        return collect(ROOT)
    found = collect(ROOT)
    found.extend(collect_res_values())
    for f in RES_FILES + (ROOT_GLUE_FILES if MODE == "all" else []):
        if os.path.isfile(f) and f not in found and _want(f):
            found.append(f)
    return sorted(found)


def block_lines(path):
    with open(path, encoding="utf-8", errors="replace") as fh:
        code = fh.read().rstrip("\n")
    block = path + "\n" + code
    return block, block.count("\n") + 1


def main():
    files = collect_all()
    if not files:
        print("no files for mode %s under %s" % (MODE, ROOT))
        return 1
    stale = lambda n: bool(
        re.fullmatch(re.escape(OUT_PREFIX) + r"\d+\.txt", n))
    for name in os.listdir("."):
        if stale(name):
            os.remove(name)
    idx = 1
    buf = []
    # rendered lines so far = sum(block lines) + 2 blank lines per separator
    current = 0

    def flush():
        nonlocal idx, buf, current
        if not buf:
            return
        name = "%s%02d.txt" % (OUT_PREFIX, idx)
        with open(name, "w", encoding="utf-8") as fh:
            fh.write("\n\n".join(buf) + "\n")
        print("%s: %d lines, %d files" % (name, current, len(buf)))
        idx += 1
        buf = []
        current = 0

    for path in files:
        block, nlines = block_lines(path)
        sep = 2 if buf else 0
        if buf and current + sep + nlines > MAX_LINES:
            flush()
            sep = 0
        buf.append(block)
        current += sep + nlines
    flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
