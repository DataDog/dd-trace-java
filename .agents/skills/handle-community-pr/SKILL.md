---
name: handle-community-pr
description: >
  Handle external contributor (fork) pull requests in dd-trace-java: why fork PRs cannot run
  internal CI or merge directly, mandatory security review before mirroring, pinned mirroring
  onto an upstream branch, handling CI and review feedback without editing the mirror branch,
  and pre-merge verification and squash-merge. Use when triaging, mirroring, refreshing, or
  preparing a community PR for CI and merge.
---

# Handle community pull requests

External contributor PRs from forks cannot run full internal CI or merge directly into `master`
(or `release/v*`) in `DataDog/dd-trace-java`. Review and iterate on the contributor's PR first,
then mirror a reviewed commit onto an upstream branch so internal CI can run and a maintainer
can squash-merge it.

See [tooling/mirror-community-pull-request.sh](../../../tooling/mirror-community-pull-request.sh)
for the repository's mirror script and conventions.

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
  just to probe CI. Before pushing (initially and on every refresh), inspect every commit patch,
  the full net diff, and any binary or non-diffable changes (`--numstat`) at the exact pinned
  `headRefOid` — paying close attention to `.github/workflows/`, `.gitlab*`, Gradle build/plugin
  scripts, dependency and `gradle.lockfile` changes, tests, and network or credential access.
  Stop and hand off to a maintainer if any changed content cannot be verified.
- **Pin the reviewed fork SHA and review replayed changes before pushing.**
  `tooling/mirror-community-pull-request.sh <PR#> [<target-branch>]` fetches the live fork branch
  without verifying a `--sha` pin and pushes immediately without pausing for post-replay review.
  To avoid pushing unreviewed commits if the fork changes between review and push (or if conflict
  resolution alters files during replay), prefer the pinned replay workflow below (or verify the
  fetched SHA and every outgoing commit/diff before pushing).
- **Keep the mirror branch a faithful mirror — never push fixes directly to it.** Do not commit
  maintainer or agent fixes onto the mirror branch to resolve review comments or CI failures;
  direct edits break the mirror and are overwritten on refresh. Route worthwhile fixes back to
  the original fork PR `#<N>`, then refresh the mirror from `#<N>`.
- **Preserve attribution and target branch.** Always mirror against the original PR's live
  `baseRefName` (not hardcoded `master`), preserve contributor credit (`Co-authored-by:`) and
  any existing AI co-author trailers, and ensure commits are signed.

## Workflow

### 1. Inspect and review the original PR `#<N>`

1. Read the original PR's live metadata (`gh pr view <N> -R DataDog/dd-trace-java --json number,title,body,state,author,headRefName,headRefOid,headRepository,headRepositoryOwner,baseRefName,labels,commits`).
2. Confirm `state` is `OPEN` and record the exact `headRefOid` and `baseRefName`.
3. Fetch the fork PR head into a dedicated ref (the leading `+` allows refreshes after force-pushes):
   ```shell
   git fetch origin +refs/pull/<N>/head:refs/remotes/origin/pr-<N>
   ```
4. Verify `git rev-parse refs/remotes/origin/pr-<N>` equals the recorded `headRefOid`. If it
   differs, restart inspection from the new SHA.
5. Record `<base-sha>` (`git rev-parse origin/<baseRefName>`) and review the pinned range:
   - `git log --patch <base-sha>..<reviewed-head-sha>`
   - `git diff <base-sha>...<reviewed-head-sha>`
   - `git log --numstat <base-sha>..<reviewed-head-sha>` and `git diff --numstat <base-sha>...<reviewed-head-sha>`
     (binary files show `- -`; inspect any binary or non-diffable content before proceeding)
   - `git rev-list --merges <base-sha>..<reviewed-head-sha>` (if merge commits are present, ask
     the contributor to rebase onto `<baseRefName>` rather than replaying merge commits, or hand
     off to a maintainer)
6. Extract every commit's author name, email, and existing `Co-authored-by:` trailers from the
   verified git range (do not rely solely on REST `/pulls/<N>/commits`, which caps at 250 commits).

### 2. Replay commits onto an upstream mirror branch

1. Create the mirror branch from `<base-sha>`:
   - Conventionally `community-pr-<N>` (or an agent's designated upstream branch prefix if
     tooling restricts branch names).
   - When refreshing an existing mirror branch, either replay cleanly onto `origin/<baseRefName>`
     and push with `--force-with-lease` (human maintainer flow), or if force-push is unavailable,
     apply the reviewed delta on top of the existing signed mirror head (or open a fresh mirror
     branch after closing the superseded PR when a clean rebuild or base-branch change is needed).
2. Cherry-pick only the commits from `<base-sha>..<reviewed-head-sha>` with commit signing (`-S`,
   or the repo-approved signing mechanism):
   - Preserve original commit messages.
   - Include `Co-authored-by: <Contributor Name> <<Contributor Email>>` on mirrored commits when
     committing under a maintainer/agent identity so GitHub credits the contributor on the commit
     and in the squash-merge message.
   - Preserve any existing `Co-authored-by:` trailers (retaining AI co-author trailers lets
     `Check pull request labels` auto-apply `tag: ai generated` once non-draft).
3. **Post-replay pre-push review (mandatory):** Before pushing (initially and on every refresh),
   review `git log --patch <base-or-prev-head>..HEAD`, `git diff <base-sha>...HEAD`, and
   `--numstat` to confirm the outgoing commits and net diff match the pinned contribution on
   `<baseRefName>` and that any conflict resolutions or refresh deltas are safe.
4. Push the signed mirror branch and verify the remote ref points to the expected commit SHA.

### 3. Open or update the mirror PR

- **Base branch:** `<baseRefName>` from `#<N>`.
- **Title:** `🪞 <N> - <original title>` — do not add `[TAG]` brackets (`Check pull requests`
  rejects bracketed tags in titles).
- **Body:** Include the original PR's summary/motivation (use `Solves #...` rather than
  `Fixes #...` for linked issues per [CONTRIBUTING.md](../../../CONTRIBUTING.md#pull-request-guidelines))
  and a mirror footer recording:
  - Original PR URL (`https://github.com/DataDog/dd-trace-java/pull/<N>`)
  - Original author (`@<login>`) and fork branch (`<fork-repo>:<fork-branch>`)
  - `Mirrored Head SHA` (`<reviewed-head-sha>`) and `Target Base Branch` (`<baseRefName>`)
  - `Closes #<N>` (keep `#`: `Check pull requests` rejects `Closes <N>` without `#`; `Closes #<N>`
    auto-closes `#<N>` on merge into `master`, while maintenance-branch merges require closing
    `#<N>` manually)
  - On refresh, update the recorded `Mirrored Head SHA` in the mirror PR body to match the new
    reviewed fork SHA.
- **Labels:** Copy applicable labels from `#<N>` and ensure `type: *`, `comp: *` (or `inst: *`),
  and `tag: community` are set (plus `tag: ai generated` if applicable).
- **Draft vs. ready:** Open as a draft first per [CONTRIBUTING.md](../../../CONTRIBUTING.md#draft-first).
  `dd-gitlab/default-pipeline` and `Run system tests` run on draft PRs; `Check pull requests`
  and `Check pull request labels` skip draft PRs and enforce labels/title/body once marked ready
  for review.

### 4. Handle CI results and review comments

Check commit-scoped statuses and check runs for the exact pushed mirror head SHA and confirm the
mirror PR's `headRefOid` and `baseRefName` have not drifted.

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
  4. Once the contributor updates `#<N>`, repeat Steps 1–3 from the new `headRefOid` to refresh
     the mirror.
- **If the finding is not worth addressing** (false positive, pre-existing behavior, or already
  explicitly scoped out on `#<N>`):
  1. Reply concisely inside the mirror PR's review thread explaining why no change is being made.
  2. Resolve the review thread without editing the mirror branch.

### 5. Pre-merge verification and squash-merge

Immediately before a maintainer merges the mirror PR:

1. Recheck **both** PRs (`gh pr view <num> -R DataDog/dd-trace-java --json state,headRefOid,baseRefName`):
   - `#<N>` must still be `OPEN` with the exact `headRefOid` and `baseRefName` recorded on the
     mirror PR. If `#<N>` was closed (e.g. withdrawn), pause for a maintainer decision rather
     than merging. If `#<N>` received new commits or changed base branch while CI ran, review
     and refresh or retarget the mirror before merging.
   - The mirror PR's live `headRefOid` and `baseRefName` must still match the verified mirror
     commit and recorded target branch.
2. Confirm required checks are green, review threads are resolved, and another maintainer has
   approved (GitHub prevents the mirror PR's author from approving their own PR).
3. **Squash and merge** into `<baseRefName>` (pinned to the verified mirror head SHA), verifying
   that `Co-authored-by: <Contributor Name> <<Contributor Email>>` is kept in the squash commit
   message.
4. If `<baseRefName>` is not the default branch (`master`), close `#<N>` manually after merge.
