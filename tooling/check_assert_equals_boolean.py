#!/usr/bin/env python3
"""Reject newly added test code that calls assertEquals(true|false, ...) instead of assertTrue/assertFalse.

`assertEquals(true, cond)` hides the intent of the check and gives a less direct failure message than
`assertTrue(cond)` / `assertFalse(cond)`; the JUnit convention of this repository (see CONV-5.8 in
.agents/skills/sdk-review/references/codebase-conventions.md) is to use the specific boolean assertion.

Many existing tests still use the long form and rewriting them all is out of scope, so only the lines added
between <base> and <head> are inspected, never the existing code base.

Only calls whose first argument is the literal `true` or `false` are reported: that is unambiguously a
boolean assertion in disguise, so a check on a value that merely happens to be a Boolean (for example
`assertEquals(expected, actual)`) is never flagged. A call that must keep the long form (for example to
assert a nullable `Boolean` without unboxing it) can say so with an `assert-equals-boolean-ok: <reason>`
comment on the same line or the line above.

Usage: check_assert_equals_boolean.py [<base> [<head>]]   (defaults: HEAD^1 HEAD)
"""

import re
import subprocess
import sys

# src/test/java, src/latestDepTest/java, src/test/java17, src/testFixtures/java, ...
TEST_JAVA = re.compile(r"(?:^|/)src/[A-Za-z0-9]*[Tt]est[A-Za-z0-9]*/java[0-9]*/.+\.java$")
# `\s` also spans line breaks, so `assertEquals(\n    true, ...` is found too
BOOLEAN_LITERAL_ASSERT = re.compile(r"\bassertEquals\s*\(\s*(true|false)\s*,")
SUPPRESSION = "assert-equals-boolean-ok"
HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")


def git(*args):
    result = subprocess.run(["git", *args], capture_output=True, text=True, encoding="utf-8", errors="replace")
    if result.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def added_lines(base, head):
    """{path: set of added line numbers} for added/modified test Java files."""
    diff = git("diff", "-U0", "--no-color", "--no-renames", "--diff-filter=AM", f"{base}..{head}", "--", "*.java")
    added, path = {}, None
    for line in diff.splitlines():
        if line.startswith("+++ "):
            path = line[6:] if line.startswith("+++ b/") else None
            if path is not None and not TEST_JAVA.search(path):
                path = None
            if path is not None:
                added.setdefault(path, set())
            continue
        hunk = HUNK.match(line)
        if hunk and path is not None:
            start, count = int(hunk.group(1)), int(hunk.group(2) or "1")
            added[path].update(range(start, start + count))
    return {p: lines for p, lines in added.items() if lines}


def is_comment(line):
    return line.lstrip().startswith(("//", "*", "/*"))


def find_problems(base, head):
    problems = []
    for path, lines in sorted(added_lines(base, head).items()):
        source = git("show", f"{head}:{path}")
        rows = source.split("\n")
        for match in BOOLEAN_LITERAL_ASSERT.finditer(source):
            number = source.count("\n", 0, match.start()) + 1
            if number not in lines or is_comment(rows[number - 1]):
                continue
            nearby = rows[number - 1] + "\n" + (rows[number - 2] if number > 1 else "")
            if SUPPRESSION in nearby:
                continue
            problems.append((path, number, match.group(1), rows[number - 1].strip()))
    return problems


def main(argv):
    base = argv[1] if len(argv) > 1 else "HEAD^1"
    head = argv[2] if len(argv) > 2 else "HEAD"
    problems = find_problems(base, head)
    for path, number, literal, text in problems:
        wanted = "assertTrue" if literal == "true" else "assertFalse"
        print(f"error: use {wanted}(...) instead of assertEquals({literal}, ...): {path}:{number}: {text}")
    if problems:
        print(
            "\nassertEquals(true, x) / assertEquals(false, x) should be assertTrue(x) / assertFalse(x): the intent is "
            "direct and the failure message is clearer.\nIf the long form is intended, add an "
            "`assert-equals-boolean-ok: <reason>` comment on the same line or the line above."
        )
        return 1
    print("No assertEquals(true|false, ...) in added test code.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
