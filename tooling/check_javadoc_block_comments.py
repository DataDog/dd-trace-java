#!/usr/bin/env python3
"""Reject newly added plain block comments that document a Java method or constructor.

AGENTS.md asks for Javadoc (`/** ... */`) to document methods. A plain `/* ... */` block right above a
method is invisible to generated Javadoc and IDE hovers, and reviewers keep asking to convert it.

Only comments on lines a change adds are checked, never existing code, because the codebase still has
older plain blocks. Only Java files under `src/main/java` are checked. The check is textual: a block
comment is reported when the next non-blank, non-annotation line starts a method or constructor
declaration that has an access, `static`, `abstract`, `default` or `synchronized` modifier.
Declarations without such a modifier (such as package-private or interface methods) are not covered, so
the check never flags a comment inside a method body that sits above a local variable.

Usage: check_javadoc_block_comments.py BASE HEAD
Add `plain-comment-ok: <reason>` in a comment on the block's first line, or the line above it, to opt out.
"""

import re
import subprocess
import sys

MAIN_SOURCES = re.compile(r"(^|/)src/main/java/.+\.java$")
HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
MODIFIER = r"(?:public|protected|private|static|final|abstract|synchronized|default|native|strictfp)"
MEMBER = re.compile(
    r"^\s*(?:" + MODIFIER + r"\s+)+"
    r"(?:<[^>{}=;]*>\s+)?"  # generic method type parameters
    r"(?:[\w.$<>\[\],?& ]+?\s+)?"  # return type, absent for constructors
    r"\w+\s*\("
)
DOCUMENTING_MODIFIER = re.compile(r"\b(?:public|protected|private|static|abstract|default|synchronized)\b")
OPT_OUT = "plain-comment-ok"


def run_git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout


def added_lines(diff):
    """Map each changed path to the set of line numbers the diff adds."""
    added, path, line = {}, None, 0
    for text in diff.splitlines():
        if text.startswith("+++ "):
            path = text[6:] if text.startswith("+++ b/") else None
        elif path is not None and (match := HUNK.match(text)):
            line = int(match.group(1))
        elif path is not None and text.startswith("+") and not text.startswith("+++"):
            added.setdefault(path, set()).add(line)
            line += 1
    return added


def is_member_declaration(text):
    match = MEMBER.match(text)
    if not match:
        return False
    before_paren = text[: match.end() - 1]
    return "=" not in before_paren and DOCUMENTING_MODIFIER.search(before_paren) is not None


def plain_block_comments(lines):
    """Yield (first, last) zero-based line indexes of every plain block comment that starts a line."""
    index = 0
    while index < len(lines):
        stripped = lines[index].strip()
        if stripped.startswith("/*") and not stripped.startswith("/**"):
            last = index
            while last < len(lines) and "*/" not in lines[last][lines[last].find("/*") + 2 if last == index else 0:]:
                last += 1
            yield index, min(last, len(lines) - 1)
            index = last
        index += 1


def violations(path, lines, added):
    """Return "path:line" for plain block comments added by the change above a method declaration."""
    found = []
    for first, last in plain_block_comments(lines):
        if first + 1 not in added:
            continue
        if OPT_OUT in lines[first] or (first > 0 and OPT_OUT in lines[first - 1]):
            continue
        following = last + 1
        while following < len(lines) and (not lines[following].strip() or lines[following].strip().startswith("@")):
            following += 1
        if following < len(lines) and is_member_declaration(lines[following]):
            found.append(f"{path}:{first + 1}")
    return found


def check(base, head):
    diff = run_git("diff", "--unified=0", "--no-color", "--no-ext-diff", "--diff-filter=AM", base, head, "--", "*.java")
    problems = []
    for path, lines_added in sorted(added_lines(diff).items()):
        if MAIN_SOURCES.search(path):
            source = run_git("show", f"{head}:{path}").splitlines()
            problems += violations(path, source, lines_added)
    return problems


def main(argv):
    if len(argv) != 3 or not argv[1] or not argv[2]:
        print("usage: check_javadoc_block_comments.py BASE HEAD (both must be non-empty)", file=sys.stderr)
        return 2
    try:
        run_git("rev-parse", "--verify", "--quiet", argv[1] + "^{commit}")
        run_git("rev-parse", "--verify", "--quiet", argv[2] + "^{commit}")
    except subprocess.CalledProcessError:
        # Fail instead of passing on an empty diff when the base cannot be resolved, e.g. in a shallow clone.
        print(f"Cannot resolve {argv[1]!r} and {argv[2]!r} to commits; is the clone shallow?", file=sys.stderr)
        return 2
    problems = check(argv[1], argv[2])
    for problem in problems:
        print(f"{problem}: use a Javadoc comment (/** ... */) to document a method, not a plain /* ... */ block")
    if problems:
        print(
            "\nAGENTS.md: 'Use concise Javadoc comments (/** ... */) for class, method, and field documentation.'\n"
            "Convert the block to Javadoc, or add 'plain-comment-ok: <reason>' on the comment's first line "
            "if it is not method documentation.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
