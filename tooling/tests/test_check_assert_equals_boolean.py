from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_assert_equals_boolean as check

TEST_FILE = "telemetry/src/test/java/datadog/telemetry/SomeTest.java"
MAIN_FILE = "telemetry/src/main/java/datadog/telemetry/Some.java"


class CheckAssertEqualsBooleanTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        previous = Path.cwd()
        self.addCleanup(lambda: os.chdir(previous))
        os.chdir(self.root)
        self.run_git("init", "-q")
        self.write(TEST_FILE, "class SomeTest {\n  void old() { assertEquals(true, x()); }\n}\n")
        self.commit("base")

    def run_git(self, *args):
        subprocess.run(["git", "-c", "user.email=t@t", "-c", "user.name=t", *args], check=True, capture_output=True)

    def write(self, path, content):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")

    def commit(self, message):
        self.run_git("add", "-A")
        self.run_git("commit", "-q", "-m", message)

    def problems(self):
        return check.find_problems("HEAD~1", "HEAD")

    def test_existing_call_is_not_reported(self):
        self.write(TEST_FILE, "class SomeTest {\n  void old() { assertEquals(true, x()); }\n  int y;\n}\n")
        self.commit("unrelated edit")
        self.assertEqual([], self.problems())

    def test_added_true_is_reported(self):
        self.write(TEST_FILE, "class SomeTest {\n  void old() { assertEquals(true, x()); }\n  void n() { assertEquals(true, y()); }\n}\n")
        self.commit("add call")
        problems = self.problems()
        self.assertEqual(1, len(problems))
        self.assertEqual((TEST_FILE, 3, "true"), problems[0][:3])

    def test_added_false_is_reported(self):
        self.write(TEST_FILE, "class SomeTest {\n  void n() { Assertions.assertEquals(false, y()); }\n}\n")
        self.commit("add call")
        self.assertEqual(1, len(self.problems()))

    def test_call_split_over_two_lines_is_reported(self):
        self.write(TEST_FILE, "class SomeTest {\n  void n() {\n    assertEquals(\n        true, y());\n  }\n}\n")
        self.commit("add split call")
        self.assertEqual(1, len(self.problems()))

    def test_boolean_assertions_are_accepted(self):
        self.write(TEST_FILE, "class SomeTest {\n  void n() { assertTrue(y()); assertFalse(z()); }\n}\n")
        self.commit("add proper calls")
        self.assertEqual([], self.problems())

    def test_non_literal_first_argument_is_not_guessed(self):
        self.write(
            TEST_FILE,
            "class SomeTest {\n  void n() {\n    assertEquals(expected, y());\n"
            '    assertEquals("true", y());\n    assertEquals(trueValue, y());\n'
            "    assertEquals(1, y());\n  }\n}\n",
        )
        self.commit("add other calls")
        self.assertEqual([], self.problems())

    def test_main_sources_are_ignored(self):
        self.write(MAIN_FILE, "class Some {\n  void n() { assertEquals(true, y()); }\n}\n")
        self.commit("add main call")
        self.assertEqual([], self.problems())

    def test_other_test_source_sets_are_covered(self):
        path = "dd-java-agent/instrumentation/foo/src/latestDepTest/java17/FooTest.java"
        self.write(path, "class FooTest {\n  void n() { assertEquals(false, y()); }\n}\n")
        self.commit("add latestDepTest")
        self.assertEqual(1, len(self.problems()))

    def test_comments_are_ignored(self):
        self.write(TEST_FILE, "class SomeTest {\n  // assertEquals(true, x) is discouraged\n  /** assertEquals(true, x) */\n}\n")
        self.commit("add comments")
        self.assertEqual([], self.problems())

    def test_suppression_comment_is_honoured_on_same_or_previous_line(self):
        self.write(
            TEST_FILE,
            "class SomeTest {\n"
            "  void a() { assertEquals(true, boxed()); } // assert-equals-boolean-ok: nullable Boolean\n"
            "  // assert-equals-boolean-ok: nullable Boolean\n"
            "  void b() { assertEquals(false, boxed()); }\n"
            "}\n",
        )
        self.commit("add suppressed calls")
        self.assertEqual([], self.problems())

    def test_main_returns_failure_exit_code(self):
        self.write(TEST_FILE, "class SomeTest {\n  void n() { assertEquals(true, y()); }\n}\n")
        self.commit("add call")
        self.assertEqual(1, check.main(["check", "HEAD~1", "HEAD"]))

    def test_main_returns_success_exit_code(self):
        self.write("README.md", "hello\n")
        self.commit("docs")
        self.assertEqual(0, check.main(["check", "HEAD~1", "HEAD"]))


if __name__ == "__main__":
    unittest.main()
