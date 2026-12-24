from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_javadoc_block_comments as check

SCRIPT = Path(__file__).resolve().parents[1] / "check_javadoc_block_comments.py"
PATH = "mod/src/main/java/Foo.java"


def found(source, added=None):
    lines = source.split("\n")
    return check.violations(PATH, lines, set(added or range(1, len(lines) + 1)))


class JavadocBlockCommentTest(unittest.TestCase):
    def test_flags_block_above_method(self):
        self.assertEqual(found("class A {\n  /*\n   * Does x.\n   */\n  public void x() {}\n}"), [PATH + ":2"])

    def test_flags_single_line_block_and_blank_line_and_annotation(self):
        self.assertEqual(found("class A {\n  /* Does x. */\n\n  @Override\n  protected int x() { return 1; }\n}"), [PATH + ":2"])

    def test_flags_constructor_default_and_generic_methods(self):
        self.assertEqual(found("/*\n c\n*/\npublic Foo(int a) {}"), [PATH + ":1"])
        self.assertEqual(found("/* c */\ndefault AgentSpan set(long id) {"), [PATH + ":1"])
        self.assertEqual(found("/* c */\nprivate static <T> List<T> of(T t) {"), [PATH + ":1"])

    def test_javadoc_and_line_comments_are_fine(self):
        self.assertEqual(found("/** Does x. */\npublic void x() {}"), [])
        self.assertEqual(found("// Does x.\npublic void x() {}"), [])

    def test_comment_above_statement_or_field_is_fine(self):
        self.assertEqual(found("/* why */\nfinal Method m = Foo.class.getMethod(\"x\");"), [])
        self.assertEqual(found("/* why */\nprivate static final Duration D = Duration.of(1, SECONDS);"), [])
        self.assertEqual(found("/* why */\nint x = compute(1);"), [])
        self.assertEqual(found("/* license */\npackage a.b;"), [])

    def test_only_added_comments_are_reported(self):
        source = "class A {\n  /* old */\n  public void x() {}\n  /* new */\n  public void y() {}\n}"
        self.assertEqual(found(source, added={4, 5}), [PATH + ":4"])

    def test_opt_out(self):
        self.assertEqual(found("/* plain-comment-ok: generated */\npublic void x() {}"), [])
        self.assertEqual(found("// plain-comment-ok: copied\n/* c */\npublic void x() {}"), [])

    def test_added_lines_from_diff(self):
        diff = "+++ b/a/B.java\n@@ -1,0 +5,2 @@\n+x\n+y\n@@ -9 +12 @@\n-o\n+z\n+++ /dev/null\n"
        self.assertEqual(check.added_lines(diff), {"a/B.java": {5, 6, 12}})

    def test_cli_exit_status(self):
        with tempfile.TemporaryDirectory(prefix="javadoc-test-") as directory:
            root = Path(directory)

            def git(*args):
                subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", *args], cwd=root, check=True, capture_output=True)

            def run(*args):
                return subprocess.run([sys.executable, str(SCRIPT), *args], cwd=root, capture_output=True, text=True)

            git("init", "--quiet")
            source = root / "m/src/main/java/A.java"
            source.parent.mkdir(parents=True)
            source.write_text("class A {\n  /* old */\n  public void x() {}\n}\n")
            git("add", "."); git("commit", "-qm", "base"); git("tag", "base")
            self.assertEqual(run("base", "HEAD").returncode, 0)
            source.write_text("class A {\n  /* old */\n  public void x() {}\n  /* new */\n  public void y() {}\n}\n")
            git("commit", "-qam", "add")
            failed = run("base", "HEAD")
            self.assertEqual(failed.returncode, 1, failed.stderr)
            self.assertIn("m/src/main/java/A.java:4", failed.stdout)
            # Test sources are out of scope.
            test_source = root / "m/src/test/java/T.java"
            test_source.parent.mkdir(parents=True)
            test_source.write_text("class T {\n  /* c */\n  public void t() {}\n}\n")
            git("add", "."); git("commit", "-qm", "test"); git("tag", "mid")
            self.assertEqual(run("mid", "HEAD").returncode, 0)
            self.assertEqual(run("", "HEAD").returncode, 2)
            self.assertEqual(run("no-such-ref", "HEAD").returncode, 2)


if __name__ == "__main__":
    unittest.main()
