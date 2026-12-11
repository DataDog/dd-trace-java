import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import textwrap
import unittest


SCRIPT_PATH = Path(__file__).resolve().parents[1] / "mirror-community-pull-request.sh"


class MirrorCommunityPullRequestTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="mirror-pr-test-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.origin = self.root / "origin.git"
        self.work = self.root / "work"
        self.bin_dir = self.root / "bin"
        self.state_dir = self.root / "gh-state"
        self.bin_dir.mkdir()
        self.state_dir.mkdir()

        # Bare origin repo with master and release/v1.42.x
        self._git(["init", "--bare", "--initial-branch=master", str(self.origin)])

        # Seed working clone
        self._git(["clone", str(self.origin), str(self.work)])
        self._git(["config", "user.name", "Maintainer"], cwd=self.work)
        self._git(["config", "user.email", "maintainer@datadoghq.com"], cwd=self.work)

        # Lightweight gpg.program stub so `git cherry-pick -S` exercises signing in CI/sandbox
        self.gpg_log = self.state_dir / "gpg.log"
        self._write_executable(
            self.bin_dir / "fake-gpg",
            textwrap.dedent(
                f"""\
                #!/bin/bash
                printf '%s\\n' "$*" >> "{self.gpg_log}"
                cat >/dev/null
                echo "[GNUPG:] SIG_CREATED D 1 8 00 1700000000 FAKEFINGERPRINT" >&2
                printf '%s\\n' "-----BEGIN PGP SIGNATURE-----" "FAKE" "-----END PGP SIGNATURE-----"
                """
            ),
        )
        self._git(["config", "gpg.program", str(self.bin_dir / "fake-gpg")], cwd=self.work)
        self._git(["config", "user.signingkey", "FAKEKEY"], cwd=self.work)

        (self.work / "README.md").write_text("base\n", encoding="utf-8")
        self._git(["add", "README.md"], cwd=self.work)
        self._git(["commit", "-m", "Initial commit"], cwd=self.work)
        self._git(["push", "-u", "origin", "master"], cwd=self.work)

        # Create a secondary base branch release/v1.42.x
        self._git(["checkout", "-b", "release/v1.42.x"], cwd=self.work)
        (self.work / "release.txt").write_text("v1.42\n", encoding="utf-8")
        self._git(["add", "release.txt"], cwd=self.work)
        self._git(["commit", "-m", "Cut release branch"], cwd=self.work)
        self._git(["push", "-u", "origin", "release/v1.42.x"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)

        # Install mock `gh` CLI
        self.gh_log = self.state_dir / "gh.log"
        self._install_mock_gh()

    def _git(self, args, cwd=None, env=None):
        full_env = os.environ.copy()
        full_env.setdefault("GIT_CONFIG_NOSYSTEM", "1")
        if env:
            full_env.update(env)
        result = subprocess.run(
            ["git", *args],
            cwd=cwd,
            env=full_env,
            capture_output=True,
            text=True,
        )
        if result.returncode != 0:
            raise AssertionError(f"git {' '.join(args)} failed:\n{result.stdout}\n{result.stderr}")
        return result.stdout.strip()

    def _write_executable(self, path: Path, content: str):
        path.write_text(content, encoding="utf-8")
        path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    def _install_mock_gh(self):
        self._write_executable(
            self.bin_dir / "gh",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, os, sys
                from pathlib import Path

                state_dir = Path("{self.state_dir}")
                log_file = state_dir / "gh.log"
                args = sys.argv[1:]
                with log_file.open("a", encoding="utf-8") as fh:
                    fh.write(json.dumps(args) + "\\n")

                if args == ["--version"]:
                    print("gh version 2.0.0-test")
                    sys.exit(0)
                if args[:2] == ["auth", "status"]:
                    print("Logged in")
                    sys.exit(0)

                def get_flag(flag):
                    if flag in args:
                        idx = args.index(flag)
                        return args[idx + 1]
                    return None

                if args[:2] == ["pr", "view"]:
                    pr_num = args[2]
                    pr_file = state_dir / f"pr_{{pr_num}}.json"
                    if not pr_file.exists():
                        sys.exit(1)
                    print(pr_file.read_text(encoding="utf-8"))
                    sys.exit(0)

                if args[:2] == ["pr", "list"]:
                    head = get_flag("--head")
                    existing = state_dir / f"existing_{{head.replace('/', '_')}}.json"
                    if existing.exists():
                        print(existing.read_text(encoding="utf-8"))
                    else:
                        print("[]")
                    sys.exit(0)

                if args[:2] == ["pr", "create"]:
                    created = state_dir / "created.json"
                    created.write_text(json.dumps(args), encoding="utf-8")
                    print("https://github.com/DataDog/dd-trace-java/pull/99999")
                    sys.exit(0)

                if args[:2] == ["pr", "edit"]:
                    edited = state_dir / "edited.json"
                    edited.write_text(json.dumps(args), encoding="utf-8")
                    sys.exit(0)

                sys.stderr.write(f"Unhandled mock gh args: {{args}}\\n")
                sys.exit(1)
                """
            ),
        )

    def _create_pr_commits(self, pr_number: int, base_branch: str, commits: list[dict]) -> str:
        """Create contributor commits off base_branch and publish them as refs/pull/<N>/head."""
        branch = f"tmp-fork-{pr_number}"
        self._git(["checkout", "-b", branch, f"origin/{base_branch}"], cwd=self.work)
        head_sha = ""
        for entry in commits:
            author_env = {
                "GIT_AUTHOR_NAME": entry.get("author_name", "External Contributor"),
                "GIT_AUTHOR_EMAIL": entry.get("author_email", "contrib@example.com"),
                "GIT_COMMITTER_NAME": entry.get("author_name", "External Contributor"),
                "GIT_COMMITTER_EMAIL": entry.get("author_email", "contrib@example.com"),
            }
            for rel_path, text in entry.get("files", {}).items():
                target = self.work / rel_path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(text, encoding="utf-8")
                self._git(["add", rel_path], cwd=self.work)
            commit_args = ["commit", "-m", entry["message"]]
            if entry.get("allow_empty"):
                commit_args.append("--allow-empty")
            self._git(commit_args, cwd=self.work, env=author_env)
            head_sha = self._git(["rev-parse", "HEAD"], cwd=self.work)

        # Publish refs/pull/<N>/head on bare origin
        self._git(["push", "--force", "origin", f"HEAD:refs/pull/{pr_number}/head"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)
        self._git(["branch", "-D", branch], cwd=self.work)
        self.assertTrue(head_sha)
        return head_sha

    def _write_pr_metadata(
        self,
        pr_number: int,
        head_sha: str,
        base_branch: str = "master",
        state: str = "OPEN",
        title: str = "Fix Scala package parsing",
        labels: list[str] | None = None,
    ):
        payload = {
            "number": pr_number,
            "state": state,
            "title": title,
            "author": {"login": "external-dev"},
            "headRefName": "fix-scala-pkg",
            "headRefOid": head_sha,
            "baseRefName": base_branch,
            "headRepository": {"name": "dd-trace-java", "nameWithOwner": "external-dev/dd-trace-java"},
            "headRepositoryOwner": {"login": "external-dev"},
            "labels": [{"name": name} for name in (labels or [])],
        }
        (self.state_dir / f"pr_{pr_number}.json").write_text(json.dumps(payload), encoding="utf-8")

    def _run_script(self, args: list[str], stdin_text: str | None = None):
        env = {k: v for k, v in os.environ.items() if not k.startswith("BASH_FUNC_")}
        env["PATH"] = f"{self.bin_dir}:{env['PATH']}"
        return subprocess.run(
            ["bash", str(SCRIPT_PATH), *args],
            cwd=self.work,
            env=env,
            input=stdin_text,
            capture_output=True,
            text=True,
        )

    def test_initial_mirror_defaults_to_pr_base_branch_pins_sha_and_filters_labels(self):
        head_sha = self._create_pr_commits(
            13963,
            "release/v1.42.x",
            [
                {
                    "files": {"fix.txt": "hello\n"},
                    "message": "Fix package parsing\n\nCo-authored-by: Helper Bot <bot@example.com>",
                }
            ],
        )
        self._write_pr_metadata(
            13963,
            head_sha,
            base_branch="release/v1.42.x",
            labels=["type: bug fix", "comp: ci visibility", "Bits AI", "type: bug"],
        )

        res = self._run_script(["--sha", head_sha.upper(), "--draft", "13963"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

        # Restored original branch
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Remote branch exists and has preserved author, trailer, and signature invocation
        remote_sha = self._git(["rev-parse", "refs/heads/community-pr-13963"], cwd=self.origin)
        author = self._git(["show", "-s", "--format=%an <%ae>", remote_sha], cwd=self.origin)
        body_msg = self._git(["show", "-s", "--format=%B", remote_sha], cwd=self.origin)
        self.assertEqual(author, "External Contributor <contrib@example.com>")
        self.assertIn("Co-authored-by: Helper Bot <bot@example.com>", body_msg)
        self.assertTrue(self.gpg_log.exists(), "expected cherry-pick -S to invoke signing")

        # Check gh pr create arguments
        create_args = json.loads((self.state_dir / "created.json").read_text(encoding="utf-8"))
        self.assertIn("--draft", create_args)
        self.assertEqual(create_args[create_args.index("--base") + 1], "release/v1.42.x")
        self.assertEqual(create_args[create_args.index("--head") + 1], "community-pr-13963")
        self.assertEqual(create_args[create_args.index("--title") + 1], "🪞 13963 - Fix Scala package parsing")
        pr_body = create_args[create_args.index("--body") + 1]
        self.assertIn(f"**Mirrored Head SHA:** {head_sha}", pr_body)
        self.assertIn("**Target Branch:** release/v1.42.x", pr_body)
        self.assertIn("Closes #13963", pr_body)

        # Collect all --label values
        labels = [create_args[i + 1] for i, tok in enumerate(create_args) if tok == "--label"]
        self.assertEqual(labels, ["comp: ci visibility", "tag: community", "type: bug fix"])

    def test_sha_mismatch_aborts_before_creating_branch(self):
        head_sha = self._create_pr_commits(14001, "master", [{"files": {"a.txt": "1\n"}, "message": "Add a"}])
        self._write_pr_metadata(14001, head_sha)

        wrong_sha = "0" * 40
        res = self._run_script(["--sha", wrong_sha, "14001"])
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("head SHA mismatch", res.stdout)
        # Branch must not have been created
        branches = self._git(["branch", "--list", "community-pr-14001"], cwd=self.work)
        self.assertEqual(branches, "")

    def test_toctou_fetched_sha_mismatch_aborts(self):
        first_sha = self._create_pr_commits(14002, "master", [{"files": {"a.txt": "1\n"}, "message": "First"}])
        second_sha = self._create_pr_commits(14002, "master", [{"files": {"a.txt": "2\n"}, "message": "Second"}])
        # PR metadata still reports first_sha, while refs/pull/14002/head points to second_sha
        self._write_pr_metadata(14002, first_sha)

        res = self._run_script(["--sha", first_sha, "14002"])
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("does not match expected head", res.stdout)
        self.assertIn(second_sha, res.stdout)

    def test_no_push_prepares_custom_branch_locally_without_push_or_pr(self):
        head_sha = self._create_pr_commits(14003, "master", [{"files": {"b.txt": "2\n"}, "message": "Add b"}])
        self._write_pr_metadata(14003, head_sha)

        res = self._run_script(["--sha", head_sha, "--branch", "custom/mirror-14003", "--no-push", "14003"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn("not pushed", res.stdout)
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "custom/mirror-14003")
        self.assertEqual((self.work / "b.txt").read_text(encoding="utf-8"), "2\n")
        self.assertFalse((self.state_dir / "created.json").exists())
        # Remote branch must not exist
        ls = self._git(["ls-remote", "--heads", "origin", "refs/heads/custom/mirror-14003"], cwd=self.work)
        self.assertEqual(ls, "")

    def test_refresh_with_yes_updates_mirrored_sha_in_existing_pr_preserving_custom_notes(self):
        first_sha = self._create_pr_commits(14004, "master", [{"files": {"c.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14004, first_sha)
        res1 = self._run_script(["--sha", first_sha, "14004"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        # Simulate existing open mirror PR with custom notes and CRLF line endings
        existing_body = (
            "# What Does This Do\r\n\r\nMaintainer summary.\r\n\r\n"
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14004\r\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\r\n"
            f"**Mirrored Head SHA:** {first_sha}\r\n\r\n"
            "Closes #14004\r\n"
        )
        (self.state_dir / "existing_community-pr-14004.json").write_text(
            json.dumps(
                [
                    {"number": 88888, "baseRefName": "master", "isCrossRepository": True},
                    {"number": 99999, "baseRefName": "master", "isCrossRepository": False},
                ]
            ),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99999.json").write_text(
            json.dumps({"number": 99999, "body": existing_body}), encoding="utf-8"
        )

        # Contributor updates PR #14004
        second_sha = self._create_pr_commits(14004, "master", [{"files": {"c.txt": "v2\n"}, "message": "v2"}])
        self._write_pr_metadata(14004, second_sha)

        res2 = self._run_script(["--sha", second_sha, "--yes", "14004"])
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)

        edit_args = json.loads((self.state_dir / "edited.json").read_text(encoding="utf-8"))
        updated_body = edit_args[edit_args.index("--body") + 1]
        self.assertIn("Maintainer summary.", updated_body)
        self.assertIn(f"**Mirrored Head SHA:** {second_sha}", updated_body)
        self.assertNotIn(first_sha, updated_body)

    def test_refresh_inserts_mirrored_sha_on_legacy_pr_body(self):
        first_sha = self._create_pr_commits(14005, "master", [{"files": {"d.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14005, first_sha)
        legacy_body = (
            "This PR mirrors the changes.\n\n"
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14005\n"
            "**Original Author:** @external-dev\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n\n"
            "Closes #14005\n"
        )
        (self.state_dir / "existing_community-pr-14005.json").write_text(
            json.dumps([{"number": 99998, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99998.json").write_text(
            json.dumps({"number": 99998, "body": legacy_body}), encoding="utf-8"
        )

        res = self._run_script(["--sha", first_sha, "--yes", "14005"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

        edit_args = json.loads((self.state_dir / "edited.json").read_text(encoding="utf-8"))
        updated_body = edit_args[edit_args.index("--body") + 1]
        self.assertIn(
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            f"**Mirrored Head SHA:** {first_sha}\n",
            updated_body,
        )

    def test_rejects_closed_pr_and_staged_changes_and_checked_out_mirror_branch(self):
        head_sha = self._create_pr_commits(14006, "master", [{"files": {"e.txt": "1\n"}, "message": "e"}])
        self._write_pr_metadata(14006, head_sha, state="CLOSED")
        res = self._run_script(["14006"])
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("is CLOSED (expected OPEN)", res.stdout)

        # Staged change must be rejected
        self._write_pr_metadata(14006, head_sha, state="OPEN")
        (self.work / "README.md").write_text("modified\n", encoding="utf-8")
        self._git(["add", "README.md"], cwd=self.work)
        res_staged = self._run_script(["14006"])
        self.assertNotEqual(res_staged.returncode, 0)
        self.assertIn("There are local changes", res_staged.stdout)
        self._git(["reset", "--hard", "HEAD"], cwd=self.work)

        # Currently checked out on the mirror branch must be rejected
        self._git(["checkout", "-b", "community-pr-14006"], cwd=self.work)
        res_checked_out = self._run_script(["--yes", "14006"])
        self.assertNotEqual(res_checked_out.returncode, 0)
        self.assertIn("Currently checked out on 'community-pr-14006'", res_checked_out.stdout)

    def test_skips_empty_commit_and_handles_stale_remote_tracking_ref(self):
        head_sha = self._create_pr_commits(
            14007,
            "master",
            [
                {"files": {}, "message": "Empty commit", "allow_empty": True},
                {"files": {"f.txt": "ok\n"}, "message": "Real commit"},
            ],
        )
        self._write_pr_metadata(14007, head_sha)

        # Create a stale local remote-tracking ref whose remote branch no longer exists
        master_sha = self._git(["rev-parse", "origin/master"], cwd=self.work)
        self._git(["update-ref", "refs/remotes/origin/community-pr-14007", master_sha], cwd=self.work)

        res = self._run_script(["--sha", head_sha, "14007"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn("(empty commit, skipping)", res.stdout)
        remote_content = self._git(["show", "refs/heads/community-pr-14007:f.txt"], cwd=self.origin)
        self.assertEqual(remote_content, "ok")

    def test_positional_target_branch_override_remains_backwards_compatible(self):
        head_sha = self._create_pr_commits(14008, "master", [{"files": {"g.txt": "ok\n"}, "message": "Add g"}])
        self._write_pr_metadata(14008, head_sha, base_branch="release/v1.42.x")

        res = self._run_script(["14008", "master"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        create_args = json.loads((self.state_dir / "created.json").read_text(encoding="utf-8"))
        self.assertEqual(create_args[create_args.index("--base") + 1], "master")
        self.assertNotIn("--draft", create_args)


if __name__ == "__main__":
    unittest.main()
