# SPDX-License-Identifier: GPL-3.0

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from merge_upstream import apply_fork_overlay, resolve_imports

SYNC_SCRIPT = Path(__file__).resolve().with_name("merge_upstream.py")


def conflict(ours, base, theirs):
    return f"<<<<<<< ours\n{ours}||||||| base\n{base}=======\n{theirs}>>>>>>> theirs\n"


HEADER = "// Copyright\n\npackage app\n\n"
BODY = "import ui.icons.AsteriskIcons as Icons\n\nfun render() = Unit\n"
OLD = "import ui.LocalLayoutDirection\n"
FORK = "import ui.LocalContext\n" + OLD
UPSTREAM = "import ui.LocalFocusManager\n"
EXPECTED = HEADER + "import ui.LocalContext\n" + UPSTREAM + BODY


class ImportTests(unittest.TestCase):
    def test_removed_import_still_referenced_by_fork(self):
        source = HEADER + conflict(FORK, OLD, UPSTREAM) + BODY + "val direction = LocalLayoutDirection.current\n"
        with self.assertRaisesRegex(ValueError, "removed import"):
            resolve_imports(source)

    def test_multiple_hunks_keep_unrelated_order_and_deduplicate_additions(self):
        first = conflict("import a.Foo\n", "", "import b.Bar\nimport a.Foo\n")
        between = "import z.Last\nimport c.First\n"
        second = conflict(UPSTREAM, OLD, FORK)
        self.assertEqual(
            resolve_imports(HEADER + first + between + second + BODY),
            HEADER + "import a.Foo\nimport b.Bar\n" + between + EXPECTED.removeprefix(HEADER),
        )

    def test_unsafe_or_ambiguous_conflicts_stop(self):
        simple = conflict(FORK, OLD, UPSTREAM)
        for bad in [
            conflict("import a.Foo\n", "", "import b.Foo\n"),
            conflict("import a.Foo\n", "import a.Foo\n", "import b.Foo\n"),
            conflict("import a.Foo\n", OLD, "import b.Bar\n"),
            conflict("import a.Foo as Bar\n", "", UPSTREAM),
            conflict("import a.*\n", "", UPSTREAM),
            conflict("import a.Icons\n", "", UPSTREAM),
            conflict(FORK, "val x = 1\n", UPSTREAM),
            conflict("val x = 2\n", "val x = 1\n", "val x = 3\n"),
            simple + conflict("val x = 2\n", "", "val x = 3\n"),
            simple + "import other.LocalContext\n",
            simple + "import other.*\n",
            simple + "<<<<<<< unfinished\n",
            'val example = """\n' + simple + '"""\n',
        ]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                resolve_imports(HEADER + bad + BODY)


def git(*args):
    return subprocess.check_output(["git", *args])


class GitMergeTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(directory.name)
        git("init", "-q", "-b", "fork")
        git("config", "user.name", "Test")
        git("config", "user.email", "test@example.com")
        git("config", "commit.gpgSign", "false")
        self.source = Path("AppContent.kt")

    def branches(self, extra=None):
        def commit(imports, name):
            self.source.write_text(HEADER + imports + BODY)
            if extra:
                Path(extra).write_text(f'{HEADER}val value = "{name}"\n')
            git("add", ".")
            git("commit", "-qm", name)

        commit(OLD, "base")
        git("branch", "upstream")
        commit(FORK, "fork")
        git("switch", "-q", "upstream")
        commit(UPSTREAM, "upstream")
        return git("diff", "--binary", "--full-index", "fork^", "fork")

    def test_release_overlay_stages_resolved_content(self):
        apply_fork_overlay(self.branches())
        self.assertEqual(git("show", ":AppContent.kt").decode(), EXPECTED)
        self.assertEqual(self.source.read_text(), EXPECTED)
        self.assertEqual(git("ls-files", "-u"), b"")

    def run_sync(self, *, success=True):
        output = Path.cwd() / ".git" / "outputs"
        output.touch()
        result = subprocess.run(
            [sys.executable, "-I", str(SYNC_SCRIPT)],
            env={**os.environ, "GITHUB_OUTPUT": str(output)},
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        return output.read_text(), result.stderr

    def test_clean_sync_does_not_request_compilation(self):
        self.branches()
        git("switch", "-q", "--detach", "fork^")
        git("fetch", "-q", ".", "upstream")
        output, _ = self.run_sync()
        self.assertEqual(output, "resolved=false\n")
        self.assertEqual(git("rev-parse", "HEAD"), git("rev-parse", "upstream"))

    def test_sync_produces_same_content_and_two_parents(self):
        self.branches()
        parents = git("rev-parse", "fork", "upstream")
        git("switch", "-q", "fork")
        git("fetch", "-q", ".", "upstream")
        output, _ = self.run_sync()
        self.assertEqual(output, "resolved=true\n")
        self.assertEqual(git("show", "HEAD:AppContent.kt").decode(), EXPECTED)
        self.assertEqual(git("rev-parse", "HEAD^1", "HEAD^2"), parents)
        self.assertEqual(git("status", "--porcelain"), b"")

    def test_sync_does_not_commit_business_conflict(self):
        self.branches(extra="Other.kt")
        git("switch", "-q", "fork")
        before = git("rev-parse", "HEAD")
        git("fetch", "-q", ".", "upstream")
        output, error = self.run_sync(success=False)
        self.assertEqual(output, "")
        self.assertIn("Other.kt", error)
        self.assertEqual(git("rev-parse", "HEAD"), before)
        self.assertIn(b"Other.kt", git("ls-files", "-u"))

    def test_mixed_conflicts_do_not_partially_resolve(self):
        overlay = self.branches(extra="settings.gradle.kts")
        with self.assertRaisesRegex(ValueError, "settings.gradle.kts"):
            apply_fork_overlay(overlay)
        self.assertIn("<<<<<<<", self.source.read_text())
        self.assertIn(b"AppContent.kt", git("ls-files", "-u"))

    def test_clean_apply_and_invalid_patch(self):
        overlay = self.branches()
        git("switch", "-q", "--detach", "fork^")
        apply_fork_overlay(overlay)
        self.assertEqual(git("write-tree"), git("rev-parse", "fork^{tree}"))
        with self.assertRaises((ValueError, subprocess.CalledProcessError)):
            apply_fork_overlay(b"invalid patch\n")


if __name__ == "__main__":
    unittest.main()
