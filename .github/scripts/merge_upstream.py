# SPDX-License-Identifier: GPL-3.0

"""Merge upstream with the fork, handling only simple Kotlin import conflicts."""

import os
import re
import subprocess
import sys
from pathlib import Path

IDENTIFIER = r"[A-Za-z_][A-Za-z_0-9]*"
QUALIFIED = rf"{IDENTIFIER}(?:\.{IDENTIFIER})+"
PACKAGE = re.compile(rf"(?:(?://[^\n]*)?\n)*package {IDENTIFIER}(?:\.{IDENTIFIER})*\n")
IMPORT = re.compile(rf"import {QUALIFIED}(?: as {IDENTIFIER})?\n")
SIDE = rf"((?:import {QUALIFIED}\n)*)"
IMPORT_CONFLICT = re.compile(
    rf"<<<<<<< [^\n]*\n{SIDE}"
    rf"\|{{7}} [^\n]*\n{SIDE}"
    rf"=======\n{SIDE}"
    r">>>>>>> [^\n]*\n"
)


def import_name(line):
    # An alias (e.g. 'as Icons') also occupies a name in this file.
    return line.split()[-1].rsplit(".", 1)[-1]


def check_import_names(imports):
    names = [import_name(line) for line in imports]
    if len(set(names)) != len(names):
        raise ValueError("Duplicate or ambiguous Kotlin import name")


def resolve_imports(source):
    package = PACKAGE.match(source)
    if not package or "\0" in source:
        raise ValueError("Expected a Kotlin package header")

    # Stop at the first declaration. Import-like text in a string is not a header.
    pos = package.end()
    header = []
    removed = set()
    resolved = False
    while pos < len(source):
        if source[pos] == "\n":
            header.append("\n")
            pos += 1
        elif line := IMPORT.match(source, pos):
            header.append(line[0])
            pos = line.end()
        elif conflict := IMPORT_CONFLICT.match(source, pos):
            ours, base, theirs = (set(side.splitlines(keepends=True)) for side in conflict.groups())
            # apply and merge reverse the sides. At least one must only add imports.
            if not (base <= ours or base <= theirs):
                raise ValueError("Both sides removed or replaced imports")
            check_import_names(ours | theirs)
            kept = (ours & theirs) | ((ours | theirs) - base)
            removed.update(import_name(line) for line in base - kept)
            header.extend(sorted(kept))
            pos = conflict.end()
            resolved = True
        else:
            break

    body = source[pos:]
    if not resolved or re.search(r"^(?:<{7}|\|{7}|={7}|>{7}|[ \t]*import\b)", body, re.MULTILINE):
        raise ValueError("Conflict outside plain Kotlin imports or unsupported import syntax")
    check_import_names(line for line in header if line.startswith("import "))
    if removed.intersection(re.findall(r"\w+", body)):
        raise ValueError("A removed import name still appears in the merged file")
    return package[0] + "".join(header) + body


def resolve_conflicts():
    entries = subprocess.check_output(["git", "ls-files", "--unmerged", "-z"])
    if not entries:
        raise ValueError("Git failed without any unmerged paths")
    stages = {}
    for entry in entries.rstrip(b"\0").split(b"\0"):
        metadata, filename = entry.split(b"\t", 1)
        mode, _, stage = metadata.split()
        path = Path(filename.decode())
        stages.setdefault(path, set()).add((mode, stage))

    # Validate every path before writing or staging any resolution.
    changes = {}
    regular_file = {(b"100644", stage) for stage in (b"1", b"2", b"3")}
    for path, records in stages.items():
        if path.suffix != ".kt" or path.is_symlink() or records != regular_file:
            raise ValueError(f"Manual merge required for {str(path)!r}")
        try:
            changes[path] = resolve_imports(path.read_bytes().decode()).encode()
        except ValueError as error:
            raise ValueError(f"Manual merge required for {str(path)!r}: {error}") from error

    for path, contents in changes.items():
        path.write_bytes(contents)
    subprocess.run(["git", "--literal-pathspecs", "add", "--", *changes], check=True)
    for path in changes:
        print(f"Resolved Kotlin import conflict in {str(path)!r}", flush=True)


def apply_fork_overlay(overlay):
    result = subprocess.run(
        ["git", "-c", "merge.conflictStyle=diff3", "apply", "--3way", "--index"], input=overlay, check=False,
    )
    if result.returncode == 1:
        resolve_conflicts()
    else:
        result.check_returncode()


def sync_upstream():
    """Return True only when the import resolver intervened in this merge."""
    bot = [
        "git", "-c", "user.name=github-actions[bot]",
        "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com",
    ]
    result = subprocess.run(
        [*bot, "-c", "merge.conflictStyle=diff3", "merge", "--no-edit", "FETCH_HEAD"], check=False,
    )
    if result.returncode == 1:
        subprocess.check_output(["git", "rev-parse", "--verify", "--quiet", "MERGE_HEAD"])
        resolve_conflicts()
        subprocess.run([*bot, "commit", "--no-edit"], check=True)
        return True
    result.check_returncode()
    return False


if __name__ == "__main__":
    try:
        resolved = sync_upstream()
        if output := os.environ.get("GITHUB_OUTPUT"):
            with open(output, "a") as stream:
                print(f"resolved={str(resolved).lower()}", file=stream)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(f"::error::{error}")
