from __future__ import annotations

import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import textwrap
import unittest
from unittest import mock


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
        self.git_config_global = self.root / "gitconfig"
        self.git_config_global.write_text("", encoding="utf-8")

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
                if [[ "$*" == *"--verify"* ]]; then
                    echo "gpg: Signature made Thu Jan  1 00:00:00 1970 UTC" >&2
                    echo "[GNUPG:] ERRSIG FAKEKEY 1 8 00 1700000000 9" >&2
                    exit 1
                fi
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
        full_env["GIT_CONFIG_NOSYSTEM"] = "1"
        full_env["GIT_CONFIG_GLOBAL"] = str(self.git_config_global)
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
                    # Optional hook: simulate a concurrent push advancing a remote branch during post-push pr view
                    view_hook = state_dir / "on_post_push_view_advance_ref.json"
                    json_fields = get_flag("--json") or ""
                    if "baseRefName" in json_fields and "body" in json_fields and view_hook.exists():
                        hook = json.loads(view_hook.read_text(encoding="utf-8"))
                        view_hook.unlink()
                        import subprocess as _sp
                        _sp.run(
                            ["git", "update-ref", hook["ref"], hook["sha"]],
                            cwd=hook["origin"],
                            check=True,
                        )
                    views_file = state_dir / f"pr_{{pr_num}}_views.json"
                    if views_file.exists():
                        views = json.loads(views_file.read_text(encoding="utf-8"))
                        if not views:
                            sys.exit(1)
                        current = views.pop(0) if len(views) > 1 else views[0]
                        views_file.write_text(json.dumps(views), encoding="utf-8")
                        print(json.dumps(current))
                        sys.exit(0)
                    pr_file = state_dir / f"pr_{{pr_num}}.json"
                    if not pr_file.exists():
                        sys.exit(1)
                    print(pr_file.read_text(encoding="utf-8"))
                    sys.exit(0)

                if args[:2] == ["pr", "list"]:
                    if (state_dir / "fail_pr_list").exists():
                        sys.stderr.write("API error listing PRs\\n")
                        sys.exit(1)
                    list_hook = state_dir / "on_pr_list_advance_ref.json"
                    if list_hook.exists():
                        hook = json.loads(list_hook.read_text(encoding="utf-8"))
                        list_hook.unlink()
                        import subprocess as _sp
                        _sp.run(
                            ["git", "update-ref", hook["ref"], hook["sha"]],
                            cwd=hook["origin"],
                            check=True,
                        )
                    head = get_flag("--head")
                    existing = state_dir / f"existing_{{head.replace('/', '_')}}.json"
                    if existing.exists():
                        print(existing.read_text(encoding="utf-8"))
                    else:
                        print("[]")
                    sys.exit(0)

                if args[:2] == ["pr", "create"]:
                    if (state_dir / "fail_pr_create").exists():
                        sys.stderr.write("Validation Failed\\n")
                        sys.exit(1)
                    created = state_dir / "created.json"
                    created.write_text(json.dumps(args), encoding="utf-8")
                    print("https://github.com/DataDog/dd-trace-java/pull/99999")
                    sys.exit(0)

                if args[:2] == ["pr", "edit"]:
                    if "--base" in args and (state_dir / "fail_pr_edit_base").exists():
                        sys.stderr.write("Base update rejected\\n")
                        sys.exit(1)
                    if "--body" in args and (state_dir / "fail_pr_edit_body").exists():
                        sys.stderr.write("Body update rejected\\n")
                        sys.exit(1)
                    edits_file = state_dir / "edits.json"
                    edits = json.loads(edits_file.read_text(encoding="utf-8")) if edits_file.exists() else []
                    edits.append(args)
                    edits_file.write_text(json.dumps(edits), encoding="utf-8")
                    (state_dir / "edited.json").write_text(json.dumps(args), encoding="utf-8")
                    edit_log = state_dir / "events.log"
                    if edit_log.exists():
                        with edit_log.open("a", encoding="utf-8") as efh:
                            efh.write("gh-pr-edit\\n")
                    edit_hook = state_dir / "on_pr_edit_advance_ref.json"
                    if edit_hook.exists():
                        hook = json.loads(edit_hook.read_text(encoding="utf-8"))
                        edit_hook.unlink()
                        import subprocess as _sp
                        _sp.run(
                            ["git", "update-ref", hook["ref"], hook["sha"]],
                            cwd=hook["origin"],
                            check=True,
                        )
                    stage_hook = state_dir / "on_pr_edit_stage_files.json"
                    if stage_hook.exists():
                        hook = json.loads(stage_hook.read_text(encoding="utf-8"))
                        stage_hook.unlink()
                        import subprocess as _sp
                        work_dir = Path(hook["work"])
                        for rel_path, content in hook["files"].items():
                            target = work_dir / rel_path
                            target.parent.mkdir(parents=True, exist_ok=True)
                            target.write_text(content, encoding="utf-8")
                            _sp.run(["git", "add", rel_path], cwd=work_dir, check=True)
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

    def _run_script(self, args: list[str], stdin_text: str | None = None, extra_env: dict[str, str] | None = None):
        env = {k: v for k, v in os.environ.items() if not k.startswith("BASH_FUNC_")}
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["GIT_CONFIG_GLOBAL"] = str(self.git_config_global)
        env["PATH"] = f"{self.bin_dir}:{env['PATH']}"
        if extra_env:
            env.update(extra_env)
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

        res = self._run_script(
            ["--sha", head_sha.upper(), "--source-base", "release/v1.42.x", "--draft", "13963"]
        )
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
        self.assertIn("**Original Base:** release/v1.42.x", pr_body)
        self.assertIn(f"**Mirrored Head SHA:** {head_sha}", pr_body)
        self.assertIn("**Target Branch:** release/v1.42.x", pr_body)
        self.assertIn("Closes #13963", pr_body)

        # Collect all --label values
        labels = [create_args[i + 1] for i, tok in enumerate(create_args) if tok == "--label"]
        self.assertEqual(labels, ["comp: ci visibility", "tag: community", "type: bug fix"])

    def test_rejects_empty_option_values_and_unpinned_or_mismatched_source_base(self):
        head_sha = self._create_pr_commits(14001, "master", [{"files": {"a.txt": "1\n"}, "message": "Add a"}])
        self._write_pr_metadata(14001, head_sha, base_branch="master")

        for bad_args, expected_msg in [
            (["--sha", "", "14001"], "Missing value for --sha"),
            (["--sha=", "14001"], "Missing value for --sha"),
            (["--source-base", "", "14001"], "Missing value for --source-base"),
            (["--source-base=", "14001"], "Missing value for --source-base"),
            (["--source-base-sha", "", "14001"], "Missing value for --source-base-sha"),
            (["--source-base-sha=", "14001"], "Missing value for --source-base-sha"),
            (["--target-sha", "", "14001"], "Missing value for --target-sha"),
            (["--target-sha=", "14001"], "Missing value for --target-sha"),
            (["--expected-local-sha", "", "14001"], "Missing value for --expected-local-sha"),
            (["--expected-local-sha=", "14001"], "Missing value for --expected-local-sha"),
            (["--expected-local-sha", "not-a-sha", "14001"], "--expected-local-sha must be a full 40-character"),
            (["--branch", "", "14001"], "Missing value for --branch"),
            (["--branch=", "14001"], "Missing value for --branch"),
            (["14001", ""], "Target branch cannot be empty"),
            (["--sha", head_sha, "14001"], "--sha requires --source-base"),
            (["--sha", head_sha, "--source-base", "release/v1.42.x", "14001"], "base branch mismatch"),
        ]:
            res = self._run_script(bad_args)
            self.assertNotEqual(res.returncode, 0, f"expected failure for {bad_args}")
            self.assertIn(expected_msg, res.stdout, f"unexpected output for {bad_args}: {res.stdout}")

        branches = self._git(["branch", "--list", "community-pr-14001"], cwd=self.work)
        self.assertEqual(branches, "")

    def test_sha_mismatch_aborts_before_creating_branch(self):
        head_sha = self._create_pr_commits(14001, "master", [{"files": {"a.txt": "1\n"}, "message": "Add a"}])
        self._write_pr_metadata(14001, head_sha)

        wrong_sha = "0" * 40
        res = self._run_script(["--sha", wrong_sha, "--source-base", "master", "14001"])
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

        res = self._run_script(["--sha", first_sha, "--source-base", "master", "14002"])
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("does not match expected head", res.stdout)
        self.assertIn(second_sha, res.stdout)

    def test_no_push_and_target_sha_publish_exact_inspected_replay_when_target_advances(self):
        head_sha = self._create_pr_commits(14003, "master", [{"files": {"b.txt": "2\n"}, "message": "Add b"}])
        self._write_pr_metadata(14003, head_sha)

        res = self._run_script(
            ["--sha", head_sha, "--source-base", "master", "--branch", "custom/mirror-14003", "--no-push", "14003"]
        )
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn("not pushed", res.stdout)
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "custom/mirror-14003")
        self.assertEqual((self.work / "b.txt").read_text(encoding="utf-8"), "2\n")
        self.assertFalse((self.state_dir / "created.json").exists())
        ls = self._git(["ls-remote", "--heads", "origin", "refs/heads/custom/mirror-14003"], cwd=self.work)
        self.assertEqual(ls, "")

        match = re.search(r"Target Base SHA:\s+([0-9a-f]{40})", res.stdout)
        self.assertIsNotNone(match, res.stdout)
        assert match is not None
        target_base_sha = match.group(1)
        local_match = re.search(r"Local Mirror SHA:\s+([0-9a-f]{40})", res.stdout)
        self.assertIsNotNone(local_match, res.stdout)
        assert local_match is not None
        local_mirror_sha = local_match.group(1)
        inspected_tree = self._git(["rev-parse", "HEAD^{tree}"], cwd=self.work)

        # Advance origin/master before publishing the inspected replay
        self._git(["checkout", "master"], cwd=self.work)
        (self.work / "later.txt").write_text("advanced master\n", encoding="utf-8")
        self._git(["add", "later.txt"], cwd=self.work)
        self._git(["commit", "-m", "Advance master"], cwd=self.work)
        self._git(["push", "origin", "master"], cwd=self.work)

        res_pub = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--target-sha",
                target_base_sha,
                "--expected-local-sha",
                local_mirror_sha,
                "--branch",
                "custom/mirror-14003",
                "--yes",
                "14003",
            ]
        )
        self.assertEqual(res_pub.returncode, 0, res_pub.stdout + res_pub.stderr)
        remote_sha = self._git(["rev-parse", "refs/heads/custom/mirror-14003"], cwd=self.origin)
        remote_parent = self._git(["rev-parse", f"{remote_sha}^"], cwd=self.origin)
        remote_tree = self._git(["rev-parse", f"{remote_sha}^{{tree}}"], cwd=self.origin)
        self.assertEqual(remote_parent, target_base_sha)
        self.assertEqual(remote_tree, inspected_tree)

        # --target-sha that is not an ancestor of target branch must fail
        release_tip = self._git(["rev-parse", "origin/release/v1.42.x"], cwd=self.work)
        res_bad = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--target-sha",
                release_tip,
                "--no-push",
                "--yes",
                "14003",
            ]
        )
        self.assertNotEqual(res_bad.returncode, 0)
        self.assertIn("not an ancestor of origin/master", res_bad.stdout)

    def test_refresh_with_yes_pushes_then_retargets_base_and_updates_metadata_together(self):
        first_sha = self._create_pr_commits(14004, "master", [{"files": {"c.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14004, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14004"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        # Simulate existing open mirror PR with custom notes and CRLF line endings targeting master
        existing_body = (
            "# What Does This Do\r\n\r\nMaintainer summary.\r\n\r\n"
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14004\r\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\r\n"
            f"**Mirrored Head SHA:** {first_sha}\r\n"
            "**Target Branch:** master\r\n\r\n"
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
            json.dumps({"number": 99999, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )

        # Contributor rebases and retargets PR #14004 onto release/v1.42.x
        second_sha = self._create_pr_commits(
            14004, "release/v1.42.x", [{"files": {"c.txt": "v2\n"}, "message": "v2"}]
        )
        self._write_pr_metadata(14004, second_sha, base_branch="release/v1.42.x")

        # First verify that if retargeting the existing PR fails after push, we exit nonzero with Partial failure and restore checkout
        fail_flag = self.state_dir / "fail_pr_edit_base"
        fail_flag.write_text("1", encoding="utf-8")
        res_fail = self._run_script(["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14004"])
        fail_flag.unlink()
        self.assertNotEqual(res_fail.returncode, 0)
        self.assertIn("Partial failure", res_fail.stdout)
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Now succeed: pushes first, then retargets base and updates body markers together in one edit
        edits_file = self.state_dir / "edits.json"
        if edits_file.exists():
            edits_file.unlink()
        res2 = self._run_script(["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14004"])
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)

        edits = json.loads(edits_file.read_text(encoding="utf-8"))
        self.assertEqual(len(edits), 1, f"expected single combined base+body edit: {edits}")
        self.assertEqual(edits[0][edits[0].index("--base") + 1], "release/v1.42.x")
        updated_body = edits[0][edits[0].index("--body") + 1]
        self.assertIn("Maintainer summary.", updated_body)
        self.assertIn("**Original Base:** release/v1.42.x", updated_body)
        self.assertIn(f"**Mirrored Head SHA:** {second_sha}", updated_body)
        self.assertIn("**Target Branch:** release/v1.42.x", updated_body)
        self.assertNotIn(first_sha, updated_body)
        self.assertNotIn("**Target Branch:** master", updated_body)

    def test_refresh_backfills_original_base_sha_and_target_on_legacy_pr_body(self):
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

        res = self._run_script(["--sha", first_sha, "--source-base", "master", "--yes", "14005"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

        edit_args = json.loads((self.state_dir / "edited.json").read_text(encoding="utf-8"))
        updated_body = edit_args[edit_args.index("--body") + 1]
        self.assertIn(
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n",
            updated_body,
        )

    def test_refresh_refuses_to_overwrite_existing_pr_for_different_contribution(self):
        first_sha = self._create_pr_commits(14009, "master", [{"files": {"x.txt": "1\n"}, "message": "x"}])
        self._write_pr_metadata(14009, first_sha, base_branch="master")

        # Seed a remote branch owned by an open PR for a different contribution (#11111)
        master_sha = self._git(["rev-parse", "origin/master"], cwd=self.work)
        self._git(["push", "origin", f"{master_sha}:refs/heads/shared-mirror"], cwd=self.work)
        (self.state_dir / "existing_shared-mirror.json").write_text(
            json.dumps([{"number": 99997, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99997.json").write_text(
            json.dumps(
                {
                    "number": 99997,
                    "body": "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/11111\n",
                }
            ),
            encoding="utf-8",
        )

        res = self._run_script(
            ["--sha", first_sha, "--source-base", "master", "--branch", "shared-mirror", "--yes", "14009"]
        )
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("does not reference PR #14009 as its Original PR", res.stdout)
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/shared-mirror"], cwd=self.origin),
            master_sha,
            "remote branch for another PR must not be overwritten",
        )

    def test_partial_failure_exits_nonzero_and_restores_checkout_when_pr_create_or_edit_fails(self):
        head_sha = self._create_pr_commits(14010, "master", [{"files": {"p.txt": "1\n"}, "message": "p"}])
        self._write_pr_metadata(14010, head_sha)

        fail_create = self.state_dir / "fail_pr_create"
        fail_create.write_text("1", encoding="utf-8")
        res_create = self._run_script(["--sha", head_sha, "--source-base", "master", "14010"])
        fail_create.unlink()
        self.assertNotEqual(res_create.returncode, 0)
        self.assertIn("Partial failure", res_create.stdout)
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Now simulate existing mirror PR where body edit fails after push
        (self.state_dir / "existing_community-pr-14010.json").write_text(
            json.dumps([{"number": 99996, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99996.json").write_text(
            json.dumps(
                {
                    "number": 99996,
                    "body": (
                        "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14010\n"
                        "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
                    ),
                }
            ),
            encoding="utf-8",
        )
        fail_body = self.state_dir / "fail_pr_edit_body"
        fail_body.write_text("1", encoding="utf-8")
        res_edit = self._run_script(["--sha", head_sha, "--source-base", "master", "--yes", "14010"])
        fail_body.unlink()
        self.assertNotEqual(res_edit.returncode, 0)
        self.assertIn("Partial failure", res_edit.stdout)
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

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

        res = self._run_script(["--sha", head_sha, "--source-base", "master", "14007"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn("(empty commit, skipping)", res.stdout)
        remote_content = self._git(["show", "refs/heads/community-pr-14007:f.txt"], cwd=self.origin)
        self.assertEqual(remote_content, "ok")

    def test_cross_branch_target_override_derives_commits_from_original_pr_base(self):
        # Advance master with an unrelated commit that does not exist on release/v1.42.x
        (self.work / "master_only.txt").write_text("unrelated master work\n", encoding="utf-8")
        self._git(["add", "master_only.txt"], cwd=self.work)
        self._git(["commit", "-m", "Unrelated master commit"], cwd=self.work)
        self._git(["push", "origin", "master"], cwd=self.work)

        # Contributor PR is based on master, and maintainer mirrors it onto release/v1.42.x
        head_sha = self._create_pr_commits(
            14008, "master", [{"files": {"g.txt": "ok\n"}, "message": "Add g"}]
        )
        self._write_pr_metadata(14008, head_sha, base_branch="master")

        res = self._run_script(["--sha", head_sha, "--source-base", "master", "14008", "release/v1.42.x"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

        tree_files = self._git(
            ["ls-tree", "-r", "--name-only", "refs/heads/community-pr-14008"], cwd=self.origin
        ).splitlines()
        self.assertIn("release.txt", tree_files)
        self.assertIn("g.txt", tree_files)
        self.assertNotIn("master_only.txt", tree_files, "unrelated master commits must not leak into release mirror")

        create_args = json.loads((self.state_dir / "created.json").read_text(encoding="utf-8"))
        self.assertEqual(create_args[create_args.index("--base") + 1], "release/v1.42.x")
        self.assertNotIn("--draft", create_args)
        pr_body = create_args[create_args.index("--body") + 1]
        self.assertIn("**Original Base:** master", pr_body)
        self.assertIn("**Target Branch:** release/v1.42.x", pr_body)

        # Reverse direction: PR based on release/v1.42.x mirrored onto master must not import release.txt
        rel_head_sha = self._create_pr_commits(
            14011, "release/v1.42.x", [{"files": {"h.txt": "rel\n"}, "message": "Add h"}]
        )
        self._write_pr_metadata(14011, rel_head_sha, base_branch="release/v1.42.x")
        res_rev = self._run_script(["14011", "master"])
        self.assertEqual(res_rev.returncode, 0, res_rev.stdout + res_rev.stderr)
        rev_files = self._git(
            ["ls-tree", "-r", "--name-only", "refs/heads/community-pr-14011"], cwd=self.origin
        ).splitlines()
        self.assertIn("master_only.txt", rev_files)
        self.assertIn("h.txt", rev_files)
        self.assertNotIn("release.txt", rev_files, "unrelated release commits must not leak into master mirror")

    def test_source_base_sha_pins_commit_range_independently_of_target_sha(self):
        # 1. Cross-branch preview -> publish even if contributor commit reaches source base and target advances
        head_sha = self._create_pr_commits(
            14012, "master", [{"files": {"cross.txt": "contrib\n"}, "message": "Cross-branch contrib"}]
        )
        self._write_pr_metadata(14012, head_sha, base_branch="master")

        res_preview = self._run_script(
            ["--sha", head_sha, "--source-base", "master", "--no-push", "14012", "release/v1.42.x"]
        )
        self.assertEqual(res_preview.returncode, 0, res_preview.stdout + res_preview.stderr)
        src_match = re.search(r"Source Base SHA:\s+([0-9a-f]{40})", res_preview.stdout)
        tgt_match = re.search(r"Target Base SHA:\s+([0-9a-f]{40})", res_preview.stdout)
        self.assertIsNotNone(src_match, res_preview.stdout)
        self.assertIsNotNone(tgt_match, res_preview.stdout)
        assert src_match is not None and tgt_match is not None
        source_base_sha = src_match.group(1)
        target_base_sha = tgt_match.group(1)
        preview_tree = self._git(["rev-parse", "HEAD^{tree}"], cwd=self.work)

        # Simulate contributor's commit reaching origin/master AND origin/release/v1.42.x advancing
        self._git(["checkout", "master"], cwd=self.work)
        self._git(["fetch", "origin", "+refs/pull/14012/head"], cwd=self.work)
        self._git(["merge", "--ff-only", "FETCH_HEAD"], cwd=self.work)
        self._git(["push", "origin", "master"], cwd=self.work)

        self._git(["checkout", "release/v1.42.x"], cwd=self.work)
        (self.work / "release_later.txt").write_text("later release\n", encoding="utf-8")
        self._git(["add", "release_later.txt"], cwd=self.work)
        self._git(["commit", "-m", "Advance release branch"], cwd=self.work)
        self._git(["push", "origin", "release/v1.42.x"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)

        res_pub = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--source-base-sha",
                source_base_sha,
                "--target-sha",
                target_base_sha,
                "--yes",
                "14012",
                "release/v1.42.x",
            ]
        )
        self.assertEqual(res_pub.returncode, 0, res_pub.stdout + res_pub.stderr)
        remote_sha = self._git(["rev-parse", "refs/heads/community-pr-14012"], cwd=self.origin)
        self.assertEqual(self._git(["rev-parse", f"{remote_sha}^"], cwd=self.origin), target_base_sha)
        self.assertEqual(self._git(["rev-parse", f"{remote_sha}^{{tree}}"], cwd=self.origin), preview_tree)

        # Non-ancestor --source-base-sha must be rejected
        release_tip = self._git(["rev-parse", "origin/release/v1.42.x"], cwd=self.work)
        res_bad = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--source-base-sha",
                release_tip,
                "--no-push",
                "--yes",
                "14012",
            ]
        )
        self.assertNotEqual(res_bad.returncode, 0)
        self.assertIn("not an ancestor of origin/master", res_bad.stdout)

        # 2. Same-branch mirror with an older --target-sha must NOT pull upstream master commits into PR range
        older_master = self._git(["rev-parse", "origin/master"], cwd=self.work)
        (self.work / "upstream_only.txt").write_text("upstream\n", encoding="utf-8")
        self._git(["add", "upstream_only.txt"], cwd=self.work)
        self._git(["commit", "-m", "Upstream master commit"], cwd=self.work)
        self._git(["push", "origin", "master"], cwd=self.work)

        pr_head = self._create_pr_commits(
            14013, "master", [{"files": {"contrib_only.txt": "mine\n"}, "message": "Only contrib"}]
        )
        self._write_pr_metadata(14013, pr_head, base_branch="master")

        res_same = self._run_script(
            [
                "--sha",
                pr_head,
                "--source-base",
                "master",
                "--target-sha",
                older_master,
                "--no-push",
                "14013",
            ]
        )
        self.assertEqual(res_same.returncode, 0, res_same.stdout + res_same.stderr)
        replayed_files = self._git(["ls-tree", "-r", "--name-only", "HEAD"], cwd=self.work).splitlines()
        self.assertIn("contrib_only.txt", replayed_files)
        self.assertNotIn(
            "upstream_only.txt",
            replayed_files,
            "older --target-sha must not pull upstream source-base commits into the mirrored contribution",
        )
        self._git(["checkout", "master"], cwd=self.work)

    def test_custom_branch_without_open_mirror_pr_requires_explicit_confirmation(self):
        head_sha = self._create_pr_commits(14014, "master", [{"files": {"k.txt": "k\n"}, "message": "Add k"}])
        self._write_pr_metadata(14014, head_sha, base_branch="master")

        # Existing remote custom branch with NO open mirror PR
        master_sha = self._git(["rev-parse", "origin/master"], cwd=self.work)
        self._git(["push", "origin", f"{master_sha}:refs/heads/teammate/wip"], cwd=self.work)

        # --yes must refuse rather than clobbering an unverified custom branch
        res_yes = self._run_script(
            ["--sha", head_sha, "--source-base", "master", "--branch", "teammate/wip", "--yes", "14014"]
        )
        self.assertNotEqual(res_yes.returncode, 0)
        self.assertIn("no open mirror PR to verify ownership", res_yes.stdout)
        self.assertEqual(self._git(["rev-parse", "refs/heads/teammate/wip"], cwd=self.origin), master_sha)

        # Without --yes, answering 'n' aborts without overwriting
        res_no = self._run_script(
            ["--sha", head_sha, "--source-base", "master", "--branch", "teammate/wip", "14014"],
            stdin_text="n\n",
        )
        self.assertNotEqual(res_no.returncode, 0)
        self.assertIn("no open mirror PR to verify ownership", res_no.stdout)
        self.assertEqual(self._git(["rev-parse", "refs/heads/teammate/wip"], cwd=self.origin), master_sha)

        # Without --yes, answering 'y' confirms and overwrites
        res_confirm = self._run_script(
            ["--sha", head_sha, "--source-base", "master", "--branch", "teammate/wip", "14014"],
            stdin_text="y\n",
        )
        self.assertEqual(res_confirm.returncode, 0, res_confirm.stdout + res_confirm.stderr)
        self.assertNotEqual(self._git(["rev-parse", "refs/heads/teammate/wip"], cwd=self.origin), master_sha)

    def test_rejected_or_superseded_refresh_never_edits_winning_pr_target_or_body(self):
        first_sha = self._create_pr_commits(14015, "master", [{"files": {"r.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14015, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14015"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14015\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14015.json").write_text(
            json.dumps([{"number": 99995, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99995.json").write_text(
            json.dumps({"number": 99995, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )

        second_sha = self._create_pr_commits(
            14015, "release/v1.42.x", [{"files": {"r.txt": "v2\n"}, "message": "v2"}]
        )
        self._write_pr_metadata(14015, second_sha, base_branch="release/v1.42.x")

        # Case 1: concurrent refresh wins push before our push -> lease fails, ZERO gh pr edit calls (winning target untouched)
        concurrent_sha = self._git(["rev-parse", "origin/release/v1.42.x"], cwd=self.work)
        (self.state_dir / "on_pr_list_advance_ref.json").write_text(
            json.dumps(
                {
                    "origin": str(self.origin),
                    "ref": "refs/heads/community-pr-14015",
                    "sha": concurrent_sha,
                }
            ),
            encoding="utf-8",
        )
        edits_file = self.state_dir / "edits.json"
        if edits_file.exists():
            edits_file.unlink()
        res_race = self._run_script(["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14015"])
        self.assertNotEqual(res_race.returncode, 0)
        self.assertFalse(edits_file.exists(), "rejected concurrent refresh must not call gh pr edit at all")
        self.assertEqual(self._git(["rev-parse", "refs/heads/community-pr-14015"], cwd=self.origin), concurrent_sha)
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Case 2: push rejected by remote hook -> ZERO gh pr edit calls
        hook_path = self.origin / "hooks" / "pre-receive"
        self._write_executable(hook_path, "#!/bin/bash\necho 'rejected by hook' >&2\nexit 1\n")
        try:
            res_reject = self._run_script(["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14015"])
        finally:
            hook_path.unlink()
        self.assertNotEqual(res_reject.returncode, 0)
        self.assertFalse(edits_file.exists(), "rejected push must not call gh pr edit at all")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Case 3: push succeeds, then a newer refresh moves remote ref before gh pr edit -> post-push check skips gh pr edit
        master_sha = self._git(["rev-parse", "origin/master"], cwd=self.work)
        (self.state_dir / "on_post_push_view_advance_ref.json").write_text(
            json.dumps(
                {
                    "origin": str(self.origin),
                    "ref": "refs/heads/community-pr-14015",
                    "sha": master_sha,
                }
            ),
            encoding="utf-8",
        )
        res_superseded = self._run_script(["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14015"])
        self.assertNotEqual(res_superseded.returncode, 0)
        self.assertIn("skipping PR #99995 update to avoid overwriting a newer refresh", res_superseded.stdout)
        self.assertFalse(edits_file.exists(), "superseded refresh must not overwrite newer refresh PR base/body")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

    def test_invalid_source_or_target_pin_preserves_local_preview_branch(self):
        head_sha = self._create_pr_commits(14017, "master", [{"files": {"preview.txt": "p\n"}, "message": "Preview"}])
        self._write_pr_metadata(14017, head_sha, base_branch="master")

        res_preview = self._run_script(["--sha", head_sha, "--source-base", "master", "--no-push", "14017"])
        self.assertEqual(res_preview.returncode, 0, res_preview.stdout + res_preview.stderr)
        preview_head = self._git(["rev-parse", "refs/heads/community-pr-14017"], cwd=self.work)
        src_match = re.search(r"Source Base SHA:\s+([0-9a-f]{40})", res_preview.stdout)
        tgt_match = re.search(r"Target Base SHA:\s+([0-9a-f]{40})", res_preview.stdout)
        self.assertIsNotNone(src_match, res_preview.stdout)
        self.assertIsNotNone(tgt_match, res_preview.stdout)
        assert src_match is not None and tgt_match is not None
        source_base_sha = src_match.group(1)
        target_base_sha = tgt_match.group(1)
        self._git(["checkout", "master"], cwd=self.work)

        # Rejecting --source-base-sha with --yes must keep the local preview branch intact
        release_tip = self._git(["rev-parse", "origin/release/v1.42.x"], cwd=self.work)
        res_bad_src = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--source-base-sha",
                release_tip,
                "--target-sha",
                target_base_sha,
                "--yes",
                "14017",
            ]
        )
        self.assertNotEqual(res_bad_src.returncode, 0)
        self.assertIn("not an ancestor of origin/master", res_bad_src.stdout)
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/community-pr-14017"], cwd=self.work),
            preview_head,
            "local preview branch must remain intact when --source-base-sha fails validation",
        )

        # Rejecting --target-sha with --yes must also keep the local preview branch intact
        res_bad_tgt = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--source-base-sha",
                source_base_sha,
                "--target-sha",
                release_tip,
                "--yes",
                "14017",
            ]
        )
        self.assertNotEqual(res_bad_tgt.returncode, 0)
        self.assertIn("not an ancestor of origin/master", res_bad_tgt.stdout)
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/community-pr-14017"], cwd=self.work),
            preview_head,
            "local preview branch must remain intact when --target-sha fails validation",
        )

    def test_refresh_rereads_pr_body_before_updating_metadata_to_preserve_concurrent_notes(self):
        first_sha = self._create_pr_commits(14016, "master", [{"files": {"n.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14016, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14016"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        initial_body = (
            "Initial mirror notes.\n\n"
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14016\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        body_with_concurrent_notes = (
            "Initial mirror notes.\n\n"
            "Maintainer note added during replay.\n\n"
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14016\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14016.json").write_text(
            json.dumps([{"number": 99994, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99994_views.json").write_text(
            json.dumps(
                [
                    {"number": 99994, "body": initial_body},
                    {"number": 99994, "body": body_with_concurrent_notes},
                ]
            ),
            encoding="utf-8",
        )

        second_sha = self._create_pr_commits(14016, "master", [{"files": {"n.txt": "v2\n"}, "message": "v2"}])
        self._write_pr_metadata(14016, second_sha, base_branch="master")
        res2 = self._run_script(["--sha", second_sha, "--source-base", "master", "--yes", "14016"])
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)

        edit_args = json.loads((self.state_dir / "edited.json").read_text(encoding="utf-8"))
        updated_body = edit_args[edit_args.index("--body") + 1]
        self.assertIn("Maintainer note added during replay.", updated_body)
        self.assertIn(f"**Mirrored Head SHA:** {second_sha}", updated_body)
        self.assertNotIn(first_sha, updated_body)

    def test_retarget_triggers_post_edit_signed_synchronize_push_and_respects_lease(self):
        first_sha = self._create_pr_commits(
            14018,
            "master",
            [{"files": {"s.txt": "v1\n"}, "message": "v1\n\nCo-authored-by: Helper <h@example.com>"}],
        )
        self._write_pr_metadata(14018, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14018"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14018\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14018.json").write_text(
            json.dumps([{"number": 99993, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99993.json").write_text(
            json.dumps({"number": 99993, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )

        # Install post-receive hook on bare origin to record exact push order and SHAs alongside gh pr edit
        events_log = self.state_dir / "events.log"
        hook_path = self.origin / "hooks" / "post-receive"
        self._write_executable(
            hook_path,
            textwrap.dedent(
                f"""\
                #!/bin/bash
                while read -r old new ref; do
                    printf 'push:%s:%s\\n' "$ref" "$new" >> "{events_log}"
                done
                """
            ),
        )

        # 1. Retargeting refresh: push #1 -> gh pr edit (--base release/v1.42.x) -> push #2 (distinct signed SHA)
        second_sha = self._create_pr_commits(
            14018,
            "release/v1.42.x",
            [{"files": {"s.txt": "v2\n"}, "message": "v2\n\nCo-authored-by: Helper <h@example.com>"}],
        )
        self._write_pr_metadata(14018, second_sha, base_branch="release/v1.42.x")
        events_log.write_text("", encoding="utf-8")
        gpg_lines_before = len(self.gpg_log.read_text(encoding="utf-8").splitlines())

        res_retarget = self._run_script(
            ["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14018"]
        )
        self.assertEqual(res_retarget.returncode, 0, res_retarget.stdout + res_retarget.stderr)
        events = events_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(events), 3, f"expected push -> gh-pr-edit -> synchronize push, got: {events}")
        self.assertTrue(events[0].startswith("push:refs/heads/community-pr-14018:"), events)
        self.assertEqual(events[1], "gh-pr-edit", events)
        self.assertTrue(events[2].startswith("push:refs/heads/community-pr-14018:"), events)

        sha1 = events[0].split(":")[-1]
        sha2 = events[2].split(":")[-1]
        self.assertNotEqual(sha1, sha2, "post-retarget push must advance HEAD to a distinct commit SHA")
        self.assertEqual(self._git(["rev-parse", "refs/heads/community-pr-14018"], cwd=self.origin), sha2)
        self.assertEqual(
            self._git(["show", "-s", "--format=%an|%ae|%ad|%T|%P|%B", sha1], cwd=self.origin),
            self._git(["show", "-s", "--format=%an|%ae|%ad|%T|%P|%B", sha2], cwd=self.origin),
            "post-retarget synchronize commit must preserve author, tree, parent, and message identically",
        )
        ct1 = int(self._git(["show", "-s", "--format=%ct", sha1], cwd=self.origin))
        ct2 = int(self._git(["show", "-s", "--format=%ct", sha2], cwd=self.origin))
        self.assertEqual(ct2, ct1 + 1)
        gpg_lines_after = len(self.gpg_log.read_text(encoding="utf-8").splitlines())
        self.assertGreaterEqual(gpg_lines_after - gpg_lines_before, 2, "both replay and synchronize amend must be signed")

        # 2. Non-retargeting refresh: single push only (no post-edit synchronize push)
        third_sha = self._create_pr_commits(
            14018,
            "release/v1.42.x",
            [{"files": {"s.txt": "v3\n"}, "message": "v3\n\nCo-authored-by: Helper <h@example.com>"}],
        )
        self._write_pr_metadata(14018, third_sha, base_branch="release/v1.42.x")
        (self.state_dir / "existing_community-pr-14018.json").write_text(
            json.dumps([{"number": 99993, "baseRefName": "release/v1.42.x", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99993.json").write_text(
            json.dumps({"number": 99993, "state": "OPEN", "baseRefName": "release/v1.42.x", "body": existing_body}),
            encoding="utf-8",
        )
        events_log.write_text("", encoding="utf-8")
        res_same_base = self._run_script(
            ["--sha", third_sha, "--source-base", "release/v1.42.x", "--yes", "14018"]
        )
        self.assertEqual(res_same_base.returncode, 0, res_same_base.stdout + res_same_base.stderr)
        same_base_events = events_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(same_base_events), 2, f"expected single push -> gh-pr-edit, got: {same_base_events}")
        self.assertTrue(same_base_events[0].startswith("push:refs/heads/community-pr-14018:"), same_base_events)
        self.assertEqual(same_base_events[1], "gh-pr-edit")

        # 3. Retargeting refresh where a concurrent push moves the remote branch before push #2:
        #    push #2 must be rejected by --force-with-lease and never overwrite the concurrent refresh
        fourth_sha = self._create_pr_commits(
            14018,
            "release/v1.42.x",
            [{"files": {"s.txt": "v4\n"}, "message": "v4\n\nCo-authored-by: Helper <h@example.com>"}],
        )
        self._write_pr_metadata(14018, fourth_sha, base_branch="release/v1.42.x")
        (self.state_dir / "existing_community-pr-14018.json").write_text(
            json.dumps([{"number": 99993, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99993.json").write_text(
            json.dumps({"number": 99993, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )
        concurrent_sha = self._git(["rev-parse", "origin/master"], cwd=self.work)
        (self.state_dir / "on_pr_edit_advance_ref.json").write_text(
            json.dumps(
                {
                    "origin": str(self.origin),
                    "ref": "refs/heads/community-pr-14018",
                    "sha": concurrent_sha,
                }
            ),
            encoding="utf-8",
        )
        res_race = self._run_script(
            ["--sha", fourth_sha, "--source-base", "release/v1.42.x", "--yes", "14018"]
        )
        self.assertNotEqual(res_race.returncode, 0)
        self.assertIn("Partial failure", res_race.stdout)
        self.assertIn("failed to push synchronize commit", res_race.stdout)
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/community-pr-14018"], cwd=self.origin),
            concurrent_sha,
            "post-retarget synchronize push must not overwrite a concurrent refresh",
        )
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

    def test_interactive_refresh_refuses_silent_retarget_when_live_pr_base_changes_during_replay(self):
        first_sha = self._create_pr_commits(14019, "master", [{"files": {"m.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14019, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14019"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14019\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        # Preflight sees baseRefName=master (matching TARGET_BRANCH=master, so no retarget prompt is shown)
        (self.state_dir / "existing_community-pr-14019.json").write_text(
            json.dumps([{"number": 99992, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        # First gh pr view (preflight body check) sees master; second gh pr view (post-push) sees release/v1.42.x
        (self.state_dir / "pr_99992_views.json").write_text(
            json.dumps(
                [
                    {"number": 99992, "state": "OPEN", "baseRefName": "master", "body": existing_body},
                    {"number": 99992, "state": "OPEN", "baseRefName": "release/v1.42.x", "body": existing_body},
                ]
            ),
            encoding="utf-8",
        )

        second_sha = self._create_pr_commits(14019, "master", [{"files": {"m.txt": "v2\n"}, "message": "v2"}])
        self._write_pr_metadata(14019, second_sha, base_branch="master")
        edits_file = self.state_dir / "edits.json"
        if edits_file.exists():
            edits_file.unlink()

        # Interactive refresh (no --yes): confirm remote overwrite and local branch delete
        res_interactive = self._run_script(
            ["--sha", second_sha, "--source-base", "master", "14019"],
            stdin_text="y\ny\n",
        )
        self.assertNotEqual(res_interactive.returncode, 0)
        self.assertIn("Partial failure", res_interactive.stdout)
        self.assertIn(
            "changed base from 'master' to 'release/v1.42.x' during refresh; skipping PR update without confirmation",
            res_interactive.stdout,
        )
        self.assertFalse(edits_file.exists(), "interactive refresh must not silently reverse a maintainer's retarget")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

    def test_resign_preserves_reviewed_tree_and_message_with_staged_files_hooks_and_show_signature(self):
        first_sha = self._create_pr_commits(14020, "master", [{"files": {"z.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14020, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14020"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14020\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14020.json").write_text(
            json.dumps([{"number": 99991, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99991.json").write_text(
            json.dumps({"number": 99991, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )

        # Contributor commit includes a '#'-prefixed line that commit.cleanup=strip would drop
        contrib_msg = "v2 fix\n\n# keep this verbatim line\nCo-authored-by: Helper <h@example.com>"
        second_sha = self._create_pr_commits(
            14020,
            "release/v1.42.x",
            [{"files": {"z.txt": "v2\n"}, "message": contrib_msg}],
        )
        self._write_pr_metadata(14020, second_sha, base_branch="release/v1.42.x")

        # Enable log.showSignature and commit.cleanup=strip, and install a mutating prepare-commit-msg hook
        self._git(["config", "log.showSignature", "true"], cwd=self.work)
        self._git(["config", "commit.cleanup", "strip"], cwd=self.work)
        hook = self.work / ".git" / "hooks" / "prepare-commit-msg"
        self._write_executable(hook, "#!/bin/bash\necho 'HOOK_REWRITE' >> \"$1\"\n")

        # Stage an unreviewed file AND a tracked-file edit during gh pr edit (before synchronize amend)
        (self.state_dir / "on_pr_edit_stage_files.json").write_text(
            json.dumps(
                {
                    "work": str(self.work),
                    "files": {
                        "unreviewed_staged.txt": "must not be published\n",
                        "README.md": "staged edit during wait\n",
                    },
                }
            ),
            encoding="utf-8",
        )

        events_log = self.state_dir / "events.log"
        events_log.write_text("", encoding="utf-8")
        self._write_executable(
            self.origin / "hooks" / "post-receive",
            textwrap.dedent(
                f"""\
                #!/bin/bash
                while read -r old new ref; do
                    printf 'push:%s:%s\\n' "$ref" "$new" >> "{events_log}"
                done
                """
            ),
        )

        res = self._run_script(["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14020"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

        events = events_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(events), 3, f"expected push -> gh-pr-edit -> synchronize push, got: {events}")
        sha1 = events[0].split(":")[-1]
        sha2 = events[2].split(":")[-1]
        self.assertNotEqual(sha1, sha2)

        # Published synchronize commit must have identical tree (no staged files leaked) and identical message (no hook/cleanup rewrite)
        self.assertEqual(
            self._git(["rev-parse", f"{sha1}^{{tree}}"], cwd=self.origin),
            self._git(["rev-parse", f"{sha2}^{{tree}}"], cwd=self.origin),
        )
        tree_files = self._git(["ls-tree", "-r", "--name-only", sha2], cwd=self.origin).splitlines()
        self.assertNotIn("unreviewed_staged.txt", tree_files)
        self.assertEqual(self._git(["show", f"{sha2}:README.md"], cwd=self.origin), "base")
        msg2 = self._git(["show", "--no-show-signature", "-s", "--format=%B", sha2], cwd=self.origin)
        self.assertIn("# keep this verbatim line", msg2)
        self.assertNotIn("HOOK_REWRITE", msg2)
        self.assertEqual(
            self._git(["show", "--no-show-signature", "-s", "--format=%B", sha1], cwd=self.origin),
            msg2,
        )

        # Clean up staged test artifacts in worktree
        self._git(["reset", "--hard", "HEAD"], cwd=self.work)

    def test_retry_after_partial_retarget_triggers_synchronize_push_even_with_fixed_committer_date(self):
        first_sha = self._create_pr_commits(14021, "master", [{"files": {"q.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14021, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14021"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14021\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14021.json").write_text(
            json.dumps([{"number": 99990, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99990.json").write_text(
            json.dumps({"number": 99990, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )

        second_sha = self._create_pr_commits(
            14021,
            "release/v1.42.x",
            [{"files": {"q.txt": "v2\n"}, "message": "v2\n\nCo-authored-by: Helper <h@example.com>"}],
        )
        self._write_pr_metadata(14021, second_sha, base_branch="release/v1.42.x")

        events_log = self.state_dir / "events.log"
        events_log.write_text("", encoding="utf-8")
        self._write_executable(
            self.origin / "hooks" / "post-receive",
            textwrap.dedent(
                f"""\
                #!/bin/bash
                while read -r old new ref; do
                    printf 'push:%s:%s\\n' "$ref" "$new" >> "{events_log}"
                done
                """
            ),
        )

        # Simulate attempt 1: push #1 succeeds, gh pr edit retargets PR to release/v1.42.x, push #2 fails
        push_counter = self.state_dir / "push_count"
        pre_receive = self.origin / "hooks" / "pre-receive"
        self._write_executable(
            pre_receive,
            textwrap.dedent(
                f"""\
                #!/bin/bash
                COUNT=0
                if [ -f "{push_counter}" ]; then
                    COUNT=$(cat "{push_counter}")
                fi
                COUNT=$((COUNT + 1))
                echo "$COUNT" > "{push_counter}"
                if [ "$COUNT" -eq 2 ]; then
                    echo "transient push failure on synchronize" >&2
                    exit 1
                fi
                """
            ),
        )

        fixed_env = {"GIT_COMMITTER_DATE": "1700000000 +0000"}
        try:
            res_partial = self._run_script(
                ["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14021"],
                extra_env=fixed_env,
            )
        finally:
            pre_receive.unlink()

        self.assertNotEqual(res_partial.returncode, 0)
        self.assertIn("Partial failure", res_partial.stdout)
        self.assertIn("failed to push synchronize commit", res_partial.stdout)
        sha_after_partial = self._git(["rev-parse", "refs/heads/community-pr-14021"], cwd=self.origin)

        # Reflect that gh pr edit succeeded during attempt 1 (PR now already targets release/v1.42.x)
        updated_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14021\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** release/v1.42.x\n"
            f"**Mirrored Head SHA:** {second_sha}\n"
            "**Target Branch:** release/v1.42.x\n"
        )
        (self.state_dir / "existing_community-pr-14021.json").write_text(
            json.dumps([{"number": 99990, "baseRefName": "release/v1.42.x", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99990.json").write_text(
            json.dumps({"number": 99990, "state": "OPEN", "baseRefName": "release/v1.42.x", "body": updated_body}),
            encoding="utf-8",
        )

        # Retry with the EXACT same fixed GIT_COMMITTER_DATE and deterministic signing:
        # must still advance the remote branch to a distinct signed SHA so CI triggers on the new base
        events_log.write_text("", encoding="utf-8")
        res_retry = self._run_script(
            ["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14021"],
            extra_env=fixed_env,
        )
        self.assertEqual(res_retry.returncode, 0, res_retry.stdout + res_retry.stderr)
        retry_events = events_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(retry_events), 2, f"expected synchronize push -> gh-pr-edit on retry, got: {retry_events}")
        self.assertTrue(retry_events[0].startswith("push:refs/heads/community-pr-14021:"), retry_events)
        self.assertEqual(retry_events[1], "gh-pr-edit")

        sha_after_retry = retry_events[0].split(":")[-1]
        self.assertNotEqual(sha_after_retry, sha_after_partial, "retry must push a new SHA to trigger CI on new base")
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/community-pr-14021"], cwd=self.origin),
            sha_after_retry,
        )
        self.assertEqual(
            self._git(["show", "-s", "--format=%an|%ae|%ad|%T|%P|%B", sha_after_partial], cwd=self.origin),
            self._git(["show", "-s", "--format=%an|%ae|%ad|%T|%P|%B", sha_after_retry], cwd=self.origin),
        )
        self.assertEqual(
            int(self._git(["show", "-s", "--format=%ct", sha_after_retry], cwd=self.origin)),
            int(self._git(["show", "-s", "--format=%ct", sha_after_partial], cwd=self.origin)) + 1,
        )

    def test_noop_push_when_remote_advances_to_replayed_sha_after_preflight_is_rejected(self):
        first_sha = self._create_pr_commits(14022, "master", [{"files": {"r.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14022, first_sha, base_branch="master")
        res1 = self._run_script(["--sha", first_sha, "--source-base", "master", "14022"])
        self.assertEqual(res1.returncode, 0, res1.stdout + res1.stderr)

        second_sha = self._create_pr_commits(
            14022,
            "release/v1.42.x",
            [{"files": {"r.txt": "v2\n"}, "message": "v2\n\nCo-authored-by: Helper <h@example.com>"}],
        )
        self._write_pr_metadata(14022, second_sha, base_branch="release/v1.42.x")

        # Produce the exact deterministic replayed commit SHA B that another concurrent refresh would push
        fixed_env = {"GIT_COMMITTER_DATE": "1700000000 +0000"}
        res_preview = self._run_script(
            ["--sha", second_sha, "--source-base", "release/v1.42.x", "--no-push", "--yes", "14022"],
            extra_env=fixed_env,
        )
        self.assertEqual(res_preview.returncode, 0, res_preview.stdout + res_preview.stderr)
        replayed_sha_b = self._git(["rev-parse", "refs/heads/community-pr-14022"], cwd=self.work)
        # Store object B in bare origin under a scratch ref so update-ref can point the mirror branch at B
        self._git(["push", "origin", f"{replayed_sha_b}:refs/tmp/replayed-14022"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)
        self._git(["branch", "-D", "community-pr-14022"], cwd=self.work)

        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14022\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {first_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14022.json").write_text(
            json.dumps([{"number": 99989, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        # Simulate another refresh publishing B after git ls-remote preflight, retargeting the PR
        # to release/v1.42.x, and failing its CI-triggering synchronize push
        (self.state_dir / "on_pr_list_advance_ref.json").write_text(
            json.dumps(
                {
                    "origin": str(self.origin),
                    "ref": "refs/heads/community-pr-14022",
                    "sha": replayed_sha_b,
                }
            ),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99989_views.json").write_text(
            json.dumps(
                [
                    {"number": 99989, "state": "OPEN", "baseRefName": "master", "body": existing_body},
                    {"number": 99989, "state": "OPEN", "baseRefName": "release/v1.42.x", "body": existing_body},
                ]
            ),
            encoding="utf-8",
        )
        edits_file = self.state_dir / "edits.json"
        if edits_file.exists():
            edits_file.unlink()

        res_race = self._run_script(
            ["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14022"],
            extra_env=fixed_env,
        )
        self.assertNotEqual(res_race.returncode, 0, "no-op push after remote advanced must fail instead of reporting success")
        self.assertIn("was a no-op ([up to date]", res_race.stdout)
        self.assertIn("remote branch changed before push", res_race.stdout)
        self.assertFalse(edits_file.exists(), "rejected no-op push must not edit the existing mirror PR")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Subsequent retry sees REMOTE_HEAD_SHA == B at preflight, re-signs to B' (+1s), and triggers CI
        (self.state_dir / "existing_community-pr-14022.json").write_text(
            json.dumps([{"number": 99989, "baseRefName": "release/v1.42.x", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99989_views.json").unlink()
        (self.state_dir / "pr_99989.json").write_text(
            json.dumps({"number": 99989, "state": "OPEN", "baseRefName": "release/v1.42.x", "body": existing_body}),
            encoding="utf-8",
        )
        res_retry = self._run_script(
            ["--sha", second_sha, "--source-base", "release/v1.42.x", "--yes", "14022"],
            extra_env=fixed_env,
        )
        self.assertEqual(res_retry.returncode, 0, res_retry.stdout + res_retry.stderr)
        remote_after_retry = self._git(["rev-parse", "refs/heads/community-pr-14022"], cwd=self.origin)
        self.assertNotEqual(remote_after_retry, replayed_sha_b)
        self.assertEqual(
            int(self._git(["show", "-s", "--format=%ct", remote_after_retry], cwd=self.origin)),
            int(self._git(["show", "-s", "--format=%ct", replayed_sha_b], cwd=self.origin)) + 1,
        )

    def test_noop_push_when_concurrent_run_creates_new_branch_at_same_sha_is_rejected(self):
        pr_sha = self._create_pr_commits(14023, "master", [{"files": {"nb.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14023, pr_sha, base_branch="master")

        fixed_env = {"GIT_COMMITTER_DATE": "1700000000 +0000"}
        res_preview = self._run_script(
            ["--sha", pr_sha, "--source-base", "master", "--no-push", "14023"],
            extra_env=fixed_env,
        )
        self.assertEqual(res_preview.returncode, 0, res_preview.stdout + res_preview.stderr)
        replayed_sha = self._git(["rev-parse", "refs/heads/community-pr-14023"], cwd=self.work)
        self._git(["push", "origin", f"{replayed_sha}:refs/tmp/replayed-14023"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)
        self._git(["branch", "-D", "community-pr-14023"], cwd=self.work)

        # Remote branch is absent at git ls-remote preflight, then created at the exact same SHA during gh pr list
        (self.state_dir / "on_pr_list_advance_ref.json").write_text(
            json.dumps(
                {
                    "origin": str(self.origin),
                    "ref": "refs/heads/community-pr-14023",
                    "sha": replayed_sha,
                }
            ),
            encoding="utf-8",
        )
        created_file = self.state_dir / "created.json"
        if created_file.exists():
            created_file.unlink()

        res = self._run_script(
            ["--sha", pr_sha, "--source-base", "master", "--yes", "14023"],
            extra_env=fixed_env,
        )
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("was a no-op ([up to date]", res.stdout)
        self.assertIn("expected remote absent", res.stdout)
        self.assertFalse(created_file.exists(), "must not create a PR after a no-op push caused by concurrent branch creation")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

    def test_retry_pr_create_on_same_sha_without_existing_pr_allows_uptodate_push(self):
        pr_sha = self._create_pr_commits(14024, "master", [{"files": {"oc.txt": "v1\n"}, "message": "v1"}])
        self._write_pr_metadata(14024, pr_sha, base_branch="master")
        fixed_env = {"GIT_COMMITTER_DATE": "1700000000 +0000"}

        # Attempt 1: branch push succeeds, gh pr create fails
        fail_create = self.state_dir / "fail_pr_create"
        fail_create.write_text("1", encoding="utf-8")
        try:
            res1 = self._run_script(["--sha", pr_sha, "--source-base", "master", "14024"], extra_env=fixed_env)
        finally:
            fail_create.unlink()
        self.assertNotEqual(res1.returncode, 0)
        self.assertIn("Partial failure", res1.stdout)
        pushed_sha = self._git(["rev-parse", "refs/heads/community-pr-14024"], cwd=self.origin)

        # Attempt 2: same fixed committer date -> same SHA already on remote with no existing PR -> allowed, creates PR
        created_file = self.state_dir / "created.json"
        if created_file.exists():
            created_file.unlink()
        res2 = self._run_script(["--sha", pr_sha, "--source-base", "master", "--yes", "14024"], extra_env=fixed_env)
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)
        self.assertTrue(created_file.exists(), "retry without an existing PR should proceed to gh pr create")
        self.assertEqual(self._git(["rev-parse", "refs/heads/community-pr-14024"], cwd=self.origin), pushed_sha)

    def test_replays_merge_history_with_skewed_committer_dates_in_topological_order(self):
        # Build a merge DAG where default `git rev-list --reverse` (sorted by committer date)
        # places child C1 (editing feature.txt) before its parent P1 (creating feature.txt):
        #   master -> P1 (t=1700000200, adds feature.txt)
        #               ├── C1 (t=1700000150, edits feature.txt)
        #               └── S1 (t=1700000300, adds side.txt)
        #             merge MG (t=1700000400, parents C1 + S1)
        master_sha = self._git(["rev-parse", "origin/master"], cwd=self.work)
        contrib_env = {
            "GIT_AUTHOR_NAME": "External Contributor",
            "GIT_AUTHOR_EMAIL": "contrib@example.com",
            "GIT_COMMITTER_NAME": "External Contributor",
            "GIT_COMMITTER_EMAIL": "contrib@example.com",
        }

        self._git(["checkout", "-b", "tmp-topo-main", "origin/master"], cwd=self.work)
        (self.work / "feature.txt").write_text("line 1\n", encoding="utf-8")
        self._git(["add", "feature.txt"], cwd=self.work)
        self._git(
            ["commit", "-m", "Add feature.txt"],
            cwd=self.work,
            env={**contrib_env, "GIT_AUTHOR_DATE": "1700000200 +0000", "GIT_COMMITTER_DATE": "1700000200 +0000"},
        )
        p1_sha = self._git(["rev-parse", "HEAD"], cwd=self.work)

        # Side branch off P1 with a newer committer timestamp
        self._git(["checkout", "-b", "tmp-topo-side", p1_sha], cwd=self.work)
        (self.work / "side.txt").write_text("side\n", encoding="utf-8")
        self._git(["add", "side.txt"], cwd=self.work)
        self._git(
            ["commit", "-m", "Add side.txt"],
            cwd=self.work,
            env={**contrib_env, "GIT_AUTHOR_DATE": "1700000300 +0000", "GIT_COMMITTER_DATE": "1700000300 +0000"},
        )

        # Child commit on main PR branch editing feature.txt with an OLDER committer timestamp than P1
        self._git(["checkout", "tmp-topo-main"], cwd=self.work)
        (self.work / "feature.txt").write_text("line 1\nline 2\n", encoding="utf-8")
        self._git(["add", "feature.txt"], cwd=self.work)
        self._git(
            ["commit", "-m", "Edit feature.txt"],
            cwd=self.work,
            env={**contrib_env, "GIT_AUTHOR_DATE": "1700000150 +0000", "GIT_COMMITTER_DATE": "1700000150 +0000"},
        )
        c1_sha = self._git(["rev-parse", "HEAD"], cwd=self.work)

        # Clean merge combining C1 and S1
        self._git(
            ["merge", "--no-ff", "-m", "Merge side branch", "tmp-topo-side"],
            cwd=self.work,
            env={**contrib_env, "GIT_AUTHOR_DATE": "1700000400 +0000", "GIT_COMMITTER_DATE": "1700000400 +0000"},
        )
        merge_sha = self._git(["rev-parse", "HEAD"], cwd=self.work)
        expected_tree = self._git(["rev-parse", "HEAD^{tree}"], cwd=self.work)

        # Sanity-check that plain `git rev-list --reverse` really puts C1 before its parent P1
        date_order_commits = self._git(
            ["rev-list", "--reverse", f"{master_sha}..{merge_sha}"], cwd=self.work
        ).splitlines()
        self.assertLess(
            date_order_commits.index(c1_sha),
            date_order_commits.index(p1_sha),
            f"fixture must reproduce date-skewed child-before-parent order, got: {date_order_commits}",
        )

        self._git(["push", "--force", "origin", "HEAD:refs/pull/14025/head"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)
        self._git(["branch", "-D", "tmp-topo-main", "tmp-topo-side"], cwd=self.work)

        self._write_pr_metadata(14025, merge_sha, base_branch="master")
        res = self._run_script(["--sha", merge_sha, "--source-base", "master", "14025"])
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn("contains merge commit(s)", res.stdout)

        mirrored_sha = self._git(["rev-parse", "refs/heads/community-pr-14025"], cwd=self.origin)
        mirrored_tree = self._git(["rev-parse", f"{mirrored_sha}^{{tree}}"], cwd=self.origin)
        self.assertEqual(mirrored_tree, expected_tree)
        self.assertEqual(self._git(["show", f"{mirrored_sha}:feature.txt"], cwd=self.origin), "line 1\nline 2")
        self.assertEqual(self._git(["show", f"{mirrored_sha}:side.txt"], cwd=self.origin), "side")

    def test_fixture_isolates_git_and_script_from_global_ssh_signing_config(self):
        hostile_home = self.root / "hostile-home"
        hostile_home.mkdir()
        hostile_gitconfig = hostile_home / ".gitconfig"
        hostile_gitconfig.write_text(
            textwrap.dedent(
                """\
                [commit]
                    gpgsign = true
                [gpg]
                    format = ssh
                [gpg "ssh"]
                    program = /nonexistent/ssh-keygen
                [user]
                    signingkey = /nonexistent/key.pub
                """
            ),
            encoding="utf-8",
        )
        with mock.patch.dict(
            os.environ,
            {
                "HOME": str(hostile_home),
                "GIT_CONFIG_GLOBAL": str(hostile_gitconfig),
            },
        ):
            head_sha = self._create_pr_commits(
                14026,
                "master",
                [{"files": {"isolated.txt": "ok\n"}, "message": "Isolated commit"}],
            )
            self._write_pr_metadata(14026, head_sha, base_branch="master")
            res = self._run_script(["--sha", head_sha, "--source-base", "master", "14026"])

        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertTrue(self.gpg_log.exists(), "expected fixture fake-gpg stub to be used for signing")
        self.assertEqual(self._git(["show", "refs/heads/community-pr-14026:isolated.txt"], cwd=self.origin), "ok")

    def test_empty_replay_when_destination_already_contains_change_stops_before_push_or_pr_edit(self):
        # First mirror PR #14027 onto master
        head_sha = self._create_pr_commits(
            14027, "master", [{"files": {"already_applied.txt": "same change\n"}, "message": "Apply change"}]
        )
        self._write_pr_metadata(14027, head_sha, base_branch="master")
        res_initial = self._run_script(["--sha", head_sha, "--source-base", "master", "14027"])
        self.assertEqual(res_initial.returncode, 0, res_initial.stdout + res_initial.stderr)

        orig_remote_sha = self._git(["rev-parse", "refs/heads/community-pr-14027"], cwd=self.origin)
        orig_local_sha = self._git(["rev-parse", "refs/heads/community-pr-14027"], cwd=self.work)

        # Independently apply the exact same change to release/v1.42.x
        self._git(["checkout", "release/v1.42.x"], cwd=self.work)
        (self.work / "already_applied.txt").write_text("same change\n", encoding="utf-8")
        self._git(["add", "already_applied.txt"], cwd=self.work)
        self._git(["commit", "-m", "Backport same change"], cwd=self.work)
        self._git(["push", "origin", "release/v1.42.x"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)

        # Set up existing open mirror PR targeting master and record any remote pushes
        existing_body = (
            "**Original PR:** https://github.com/DataDog/dd-trace-java/pull/14027\n"
            "**Original Branch:** external-dev/dd-trace-java:fix-scala-pkg\n"
            "**Original Base:** master\n"
            f"**Mirrored Head SHA:** {head_sha}\n"
            "**Target Branch:** master\n"
        )
        (self.state_dir / "existing_community-pr-14027.json").write_text(
            json.dumps([{"number": 99988, "baseRefName": "master", "isCrossRepository": False}]),
            encoding="utf-8",
        )
        (self.state_dir / "pr_99988.json").write_text(
            json.dumps({"number": 99988, "state": "OPEN", "baseRefName": "master", "body": existing_body}),
            encoding="utf-8",
        )

        events_log = self.state_dir / "events.log"
        events_log.write_text("", encoding="utf-8")
        self._write_executable(
            self.origin / "hooks" / "post-receive",
            textwrap.dedent(
                f"""\
                #!/bin/bash
                while read -r old new ref; do
                    printf 'push:%s:%s\\n' "$ref" "$new" >> "{events_log}"
                done
                """
            ),
        )
        edits_file = self.state_dir / "edits.json"
        if edits_file.exists():
            edits_file.unlink()

        # Refreshing the existing mirror onto release/v1.42.x produces an empty replay:
        # must stop before pushing or editing the PR, and leave remote and local refs intact.
        res_empty = self._run_script(
            ["--sha", head_sha, "--source-base", "master", "--yes", "14027", "release/v1.42.x"]
        )
        self.assertNotEqual(res_empty.returncode, 0)
        self.assertIn("Empty replay", res_empty.stdout)
        self.assertIn("destination already contains these changes", res_empty.stdout)
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/community-pr-14027"], cwd=self.origin),
            orig_remote_sha,
            "original remote mirror ref must remain untouched on empty replay",
        )
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/community-pr-14027"], cwd=self.work),
            orig_local_sha,
            "original local mirror ref must be restored on empty replay",
        )
        self.assertEqual(events_log.read_text(encoding="utf-8").splitlines(), [], "no push may run on empty replay")
        self.assertFalse(edits_file.exists(), "no gh pr edit may be sent on empty replay")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

        # Preview mode (--no-push) onto a destination that already contains the change also fails cleanly
        res_preview_empty = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--no-push",
                "--branch",
                "preview-empty-14027",
                "14027",
                "release/v1.42.x",
            ]
        )
        self.assertNotEqual(res_preview_empty.returncode, 0)
        self.assertIn("Empty replay", res_preview_empty.stdout)
        self.assertEqual(self._git(["branch", "--list", "preview-empty-14027"], cwd=self.work), "")
        self.assertEqual(self._git(["rev-parse", "--abbrev-ref", "HEAD"], cwd=self.work), "master")

    def test_custom_local_branch_without_open_mirror_pr_is_protected_in_preview_and_publish(self):
        head_sha = self._create_pr_commits(14028, "master", [{"files": {"preview_only.txt": "p\n"}, "message": "Add p"}])
        self._write_pr_metadata(14028, head_sha, base_branch="master")

        # Create an unpublished local branch with maintainer notes and switch back to master
        self._git(["checkout", "-b", "scratch/maintainer-notes"], cwd=self.work)
        (self.work / "notes.txt").write_text("unpublished notes\n", encoding="utf-8")
        self._git(["add", "notes.txt"], cwd=self.work)
        self._git(["commit", "-m", "Maintainer notes"], cwd=self.work)
        notes_sha = self._git(["rev-parse", "HEAD"], cwd=self.work)
        self._git(["checkout", "master"], cwd=self.work)

        # 1. Non-interactive preview (--no-push --yes --branch <custom>) must NOT clobber the unpublished local branch
        res_preview_yes = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--no-push",
                "--yes",
                "--branch",
                "scratch/maintainer-notes",
                "14028",
            ]
        )
        self.assertNotEqual(res_preview_yes.returncode, 0)
        self.assertIn("no open mirror PR to verify ownership", res_preview_yes.stdout)
        self.assertEqual(
            self._git(["rev-parse", "refs/heads/scratch/maintainer-notes"], cwd=self.work),
            notes_sha,
            "unpublished local custom branch must survive unverified non-interactive preview",
        )

        # 2. Non-interactive publish (--yes --branch <custom>) with no remote ref or PR must also refuse
        res_publish_yes = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--yes",
                "--branch",
                "scratch/maintainer-notes",
                "14028",
            ]
        )
        self.assertNotEqual(res_publish_yes.returncode, 0)
        self.assertIn("no open mirror PR to verify ownership", res_publish_yes.stdout)
        self.assertEqual(self._git(["rev-parse", "refs/heads/scratch/maintainer-notes"], cwd=self.work), notes_sha)
        self.assertEqual(
            self._git(["ls-remote", "--heads", "origin", "refs/heads/scratch/maintainer-notes"], cwd=self.work),
            "",
        )

        # 3. Mismatched --expected-local-sha must refuse without modifying the local branch
        res_bad_local = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--no-push",
                "--yes",
                "--branch",
                "scratch/maintainer-notes",
                "--expected-local-sha",
                "0" * 40,
                "14028",
            ]
        )
        self.assertNotEqual(res_bad_local.returncode, 0)
        self.assertIn("does not match --expected-local-sha", res_bad_local.stdout)
        self.assertEqual(self._git(["rev-parse", "refs/heads/scratch/maintainer-notes"], cwd=self.work), notes_sha)

        # 4. Interactive preview answering 'n' must warn and keep the local branch intact
        res_preview_no = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--no-push",
                "--branch",
                "scratch/maintainer-notes",
                "14028",
            ],
            stdin_text="n\n",
        )
        self.assertNotEqual(res_preview_no.returncode, 0)
        self.assertIn("no open mirror PR to verify ownership", res_preview_no.stdout)
        self.assertEqual(self._git(["rev-parse", "refs/heads/scratch/maintainer-notes"], cwd=self.work), notes_sha)

        # 5. Passing the exact inspected tip via --expected-local-sha allows non-interactive replacement
        res_preview_ok = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--no-push",
                "--yes",
                "--branch",
                "scratch/maintainer-notes",
                "--expected-local-sha",
                notes_sha,
                "14028",
            ]
        )
        self.assertEqual(res_preview_ok.returncode, 0, res_preview_ok.stdout + res_preview_ok.stderr)
        new_preview_sha = self._git(["rev-parse", "refs/heads/scratch/maintainer-notes"], cwd=self.work)
        self.assertNotEqual(new_preview_sha, notes_sha)
        self.assertIn(f"Local Mirror SHA: {new_preview_sha}", res_preview_ok.stdout)
        self._git(["checkout", "master"], cwd=self.work)

        # 6. Providing --expected-local-sha when the local branch does not exist fails cleanly
        res_missing = self._run_script(
            [
                "--sha",
                head_sha,
                "--source-base",
                "master",
                "--no-push",
                "--yes",
                "--branch",
                "scratch/does-not-exist",
                "--expected-local-sha",
                notes_sha,
                "14028",
            ]
        )
        self.assertNotEqual(res_missing.returncode, 0)
        self.assertIn("does not exist", res_missing.stdout)


if __name__ == "__main__":
    unittest.main()
