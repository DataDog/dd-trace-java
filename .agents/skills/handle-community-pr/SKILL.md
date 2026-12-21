---
name: handle-community-pr
description: >
  Handle external contributor (fork) pull requests in dd-trace-java using
  tooling/mirror-community-pull-request.sh: why fork PRs cannot run internal CI or merge directly,
  mandatory security review before mirroring, running and refreshing mirrors with --sha,
  --source-base, and --source-base-sha, routing CI and review feedback back to the contributor PR
  without editing the mirror branch, and pre-merge verification. Use when triaging, mirroring,
  refreshing, or preparing a community PR for CI and merge.
---

# Handle community pull requests

External contributor PRs from forks cannot run full internal CI or merge directly into `master`
(or `release/v*`) in `DataDog/dd-trace-java`. Review and iterate on the contributor's PR first,
then use [tooling/mirror-community-pull-request.sh](../../../tooling/mirror-community-pull-request.sh)
to mirror the reviewed commit onto an upstream branch so internal CI can run and a maintainer can
squash-merge it.

## Why fork PRs fail CI and cannot merge directly

- **Internal GitLab CI is withheld by design.** Required `dd-gitlab/default-pipeline` does not
  run on external forks so untrusted code cannot execute on internal runners with credentials.
- **OIDC GitHub Actions fail immediately on forks.** Workflows triggered by `on: pull_request`
  that call `DataDog/dd-octo-sts-action` (`Check pull requests`, `Check pull request labels`,
  `Enforce Groovy migration`, `Check pull request size`) fail on forks because GitHub withholds
  `id-token: write`. Treat those failures as a fork-CI limitation, not a defect in the diff.
- **Protected branch rules.** `master` enforces signed commits (`required_signatures`), required
  CI checks, label checks, and maintainer approval.

## Core rules

- **Review before mirroring (mandatory security gate).** Mirroring copies fork code onto an
  upstream branch where credentialed CI runs. Never mirror unreviewed or speculative fork code
  just to probe CI. Before running the mirror script (initially and on every refresh), inspect
  every commit patch, the full net diff, and any binary or non-diffable changes (`--numstat`) at
  the exact `headRefOid` — paying close attention to `.github/workflows/`, `.gitlab*`, Gradle
  build/plugin scripts, dependency and `gradle.lockfile` changes, tests, and network or credential
  access. Stop and hand off to a maintainer if any changed content cannot be verified.
- **Use `tooling/mirror-community-pull-request.sh` with `--sha`, `--source-base`, and
  `--source-base-sha`.** Do not manually re-implement the mirror branch creation, cherry-picking,
  signing, PR body, or label wiring that the script already handles. Always pass
  `--sha <reviewed-head-sha> --source-base <baseRefName> --source-base-sha <source-base-sha>`
  so the script aborts if `#<N>` moved, was retargeted, or its reviewed source base changed after
  your review.
- **Keep the mirror branch a faithful mirror — never push fixes directly to it.** Do not commit
  maintainer or agent fixes onto the mirror branch to resolve review comments or CI failures;
  direct edits break the mirror and are overwritten when the script refreshes it. Route
  worthwhile fixes back to the original fork PR `#<N>`, then refresh the mirror with the script.

## Workflow

### 1. Inspect and review the original PR `#<N>`

1. Read the original PR's live metadata and confirm `state` is `OPEN`:
   ```shell
   gh pr view <N> -R DataDog/dd-trace-java \
     --json number,title,body,state,author,headRefName,headRefOid,baseRefName,labels
   ```
   Record the exact `headRefOid` (`<reviewed-head-sha>`) and `baseRefName`.
2. Fetch the base branch and PR head into local refs, record `<source-base-sha>`, and confirm
   the fetched PR head matches `<reviewed-head-sha>`:
   ```shell
   git fetch origin "+refs/heads/<baseRefName>:refs/remotes/origin/<baseRefName>"
   git fetch origin "+refs/pull/<N>/head:refs/remotes/origin/pr-<N>"
   git rev-parse refs/remotes/origin/<baseRefName>
   git rev-parse refs/remotes/origin/pr-<N>
   ```
   Record `refs/remotes/origin/<baseRefName>` as `<source-base-sha>`. If
   `refs/remotes/origin/pr-<N>` differs from `<reviewed-head-sha>`, restart inspection from the
   live SHA.
3. Review the pinned change set against `<source-base-sha>`:
   - `git log --diff-merges=first-parent --patch <source-base-sha>..<reviewed-head-sha>`
   - `git diff <source-base-sha>...<reviewed-head-sha>`
   - `git log --diff-merges=first-parent --numstat <source-base-sha>..<reviewed-head-sha>` and
     `git diff --numstat <source-base-sha>...<reviewed-head-sha>` (binary files show `- -`)
   - `git rev-list --merges <source-base-sha>..<reviewed-head-sha>` (if merge commits are
     present, prefer asking the contributor to rebase onto `<baseRefName>`)

### 2. Mirror or refresh with `tooling/mirror-community-pull-request.sh`

Run the script from a clean checkout (it selects commits relative to `#<N>`'s `baseRefName`,
defaults the mirror target to `<baseRefName>`, signs commits with `-S`, preserves commit
authorship and trailers, adds `tag: community`, and records/updates `Original Base`,
`Mirrored Head SHA`, and `Target Branch` on the mirror PR):

- **Initial mirror** (prefer `--draft` first per [CONTRIBUTING.md](../../../CONTRIBUTING.md#draft-first)):
  ```shell
  ./tooling/mirror-community-pull-request.sh \
    --sha <reviewed-head-sha> --source-base <baseRefName> \
    --source-base-sha <source-base-sha> --draft <N>
  ```
- **Inspect replayed commits before pushing** (recommended if `<target-branch>` has moved or
  conflicts are possible):
  ```shell
  ./tooling/mirror-community-pull-request.sh \
    --sha <reviewed-head-sha> --source-base <baseRefName> \
    --source-base-sha <source-base-sha> --no-push <N> [<target-branch>]
  ```
  Record the `Target Base SHA` (`<target-base-sha>`) and `Local Mirror SHA` (`<local-mirror-sha>`)
  printed by the script alongside your pinned `Source Base SHA` (`<source-base-sha>`), inspect
  `git log --patch <target-base-sha>..HEAD` and `git diff --numstat <target-base-sha>...HEAD`, then
  switch off the mirror branch and publish that exact replay by passing
  `--source-base-sha <source-base-sha> --target-sha <target-base-sha>` (plus `--yes` to replace the
  local branch). If you used a custom mirror branch (`--branch <name>`) without an existing open
  mirror PR, also pass `--expected-local-sha <local-mirror-sha>` (or omit `--yes` to confirm
  replacing the local branch interactively). If you overrode the destination, append the same
  `<target-branch>` as the second positional argument:
  ```shell
  ./tooling/mirror-community-pull-request.sh \
    --sha <reviewed-head-sha> --source-base <baseRefName> \
    --source-base-sha <source-base-sha> --target-sha <target-base-sha> \
    [--branch <name> --expected-local-sha <local-mirror-sha>] --draft --yes <N> [<target-branch>]
  ```
- **Refresh an existing mirror** after `#<N>` receives new commits or is retargeted (repeat Step 1
  on the new SHA, base, and source base SHA first). If you used a custom mirror branch, pass the
  same `--branch <name>`. If you overrode the destination, append the same `<target-branch>` as
  the second positional argument so `--yes` keeps that destination:
  ```shell
  ./tooling/mirror-community-pull-request.sh \
    --sha <new-reviewed-head-sha> --source-base <new-baseRefName> \
    --source-base-sha <new-source-base-sha> [--branch <name>] --yes <N> [<target-branch>]
  ```
- **Useful overrides:** pass `<target-branch>` as a second positional argument to replay onto a
  different destination branch (commits are still derived from `<baseRefName>`), or
  `--branch <name>` if your environment restricts upstream branch prefixes (if a custom local or
  remote branch already exists without an open mirror PR, omit `--yes` so you explicitly confirm
  the overwrite, or pass `--expected-local-sha <sha>` when replacing an inspected local branch).

After opening the mirror PR, verify that it has required `type: *` and `comp: *` (or `inst: *`)
labels (plus `tag: community`) and a compliant title (no `[TAG]` brackets) before marking it
ready for review. `dd-gitlab/default-pipeline` and `Run system tests` run on draft PRs;
`Check pull requests` and `Check pull request labels` enforce metadata once non-draft.

### 3. Handle CI results and review comments

Check commit-scoped statuses and check runs for the pushed mirror head SHA and confirm the mirror
PR's `headRefOid` and `baseRefName` have not drifted.

For every review comment on the mirror PR (human reviewers, Bits Code Review, or Codex) or any
CI failure caused by the change:

- **Do not push code fixes directly to the mirror branch.**
- **If the finding is genuinely worth addressing:**
  1. Check `#<N>` first so you do not duplicate an existing request.
  2. Comment on the **original PR `#<N>`** naming the finding, file/line, and why it matters,
     asking the contributor to push the update there (maintainers may push directly to the fork
     branch only if the contributor enabled "Allow edits by maintainers").
  3. Reply in the mirror PR's review thread linking to the comment on `#<N>` and stating that
     the mirror will be refreshed once `#<N>` is updated. Do not mark the mirror ready to merge
     while waiting on `#<N>`.
  4. Once the contributor updates `#<N>`, repeat Steps 1–2 with the new `--sha`, `--source-base`,
     and `--source-base-sha` (plus the same `--branch` and `<target-branch>` overrides, if any) to
     refresh the mirror.
- **If the finding is not worth addressing** (false positive, pre-existing behavior, or already
  explicitly scoped out on `#<N>`):
  1. Reply concisely inside the mirror PR's review thread explaining why no change is being made.
  2. Resolve the review thread without editing the mirror branch.

### 4. Pre-merge verification and squash-merge

Immediately before a maintainer merges the mirror PR:

1. Recheck **both** PRs (`gh pr view <num> -R DataDog/dd-trace-java --json state,headRefOid,baseRefName`):
   - `#<N>` must still be `OPEN` with the exact `Mirrored Head SHA` and `Original Base` recorded
     in the mirror PR body. If `#<N>` was closed (e.g. withdrawn), pause for a maintainer
     decision rather than merging. If `#<N>` changed or was retargeted while CI ran, re-review
     and refresh first.
   - The mirror PR's live `headRefOid` and `baseRefName` must still match the verified mirror
     commit and recorded `Target Branch` (which may differ from `Original Base` when an intentional
     `<target-branch>` override was used).
2. Confirm required checks are green, review threads are resolved, and another maintainer has
   approved (GitHub prevents the mirror PR's author from approving their own PR).
3. **Squash and merge** into the mirror's `Target Branch` (pinned to the verified mirror head SHA),
   keeping contributor attribution (`Co-authored-by:`) in the squash commit message.
4. Merging into the default branch (`master`) auto-closes `#<N>` via the `Closes #<N>` line
   added by the script (do not remove it); if the mirror's `Target Branch` is not `master`, close
   `#<N>` manually after merge.

<!-- Changing this guidance? Add or update and run the matching eval. See .llm-validation/README.md. -->
