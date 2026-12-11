#!/bin/bash
set -euo pipefail

#
# Handling community pull requests.
#
# The main way to handle community contributions is to collaborate directly on the contributor's pull request.
# If not enabled, please ask the contributor to enable the option "Allow edits by maintainers".
# This allows maintainers to push commits to the contributor's branch.
# Then, use this script to mirror the PR to a branch in the main repository.
# This allows running CI with the maintainer's permissions.
#
# Few hints:
# - Always review the PR diff at a specific commit SHA before mirroring onto an upstream branch,
#   and pass --sha <sha> so the mirrored head matches what you reviewed.
# - Avoid merge commits with the target branch and rebase the contributor's branch instead.
# - Avoid pushing changes directly to the mirror branch as it will be overwritten when rerunning the script.
#
# Usage: mirror-community-pull-request.sh [options] <pr-number> [<target-branch>]

REPO="DataDog/dd-trace-java"
PR_NUMBER=""
TARGET_BRANCH_OVERRIDE=""
EXPECTED_SHA=""
MIRROR_BRANCH_OVERRIDE=""
DRAFT=false
NO_PUSH=false
AUTO_YES=false

usage() {
    echo "Usage: $0 [options] <pr-number> [<target-branch>]"
    echo ""
    echo "Arguments:"
    echo "  <pr-number>          PR number to mirror"
    echo "  <target-branch>      Target branch for the mirror (default: the PR's base branch)"
    echo ""
    echo "Options:"
    echo "  --sha <sha>          Require the PR head commit to match this full 40-char SHA"
    echo "  --branch <name>      Override mirror branch name (default: community-pr-<pr-number>)"
    echo "  --draft              Open a new mirror PR as a draft"
    echo "  --no-push            Replay commits locally without pushing or opening/updating a PR"
    echo "  -y, --yes            Overwrite existing local/remote mirror branch without prompting"
    echo "  -h, --help           Show this help message"
    echo ""
    echo "This script mirrors a reviewed community PR to an upstream branch so internal CI can run."
    echo "It cherry-picks and signs (-S) each commit onto 'community-pr-<number>' (or --branch)."
}

#
# Parse arguments.
#
POSITIONAL=()
while [ $# -gt 0 ]; do
    case "$1" in
        --sha)
            if [ $# -lt 2 ]; then
                echo "❌ Missing value for --sha"
                exit 1
            fi
            EXPECTED_SHA=$2
            shift 2
            ;;
        --sha=*)
            EXPECTED_SHA=${1#--sha=}
            shift
            ;;
        --branch)
            if [ $# -lt 2 ]; then
                echo "❌ Missing value for --branch"
                exit 1
            fi
            MIRROR_BRANCH_OVERRIDE=$2
            shift 2
            ;;
        --branch=*)
            MIRROR_BRANCH_OVERRIDE=${1#--branch=}
            shift
            ;;
        --draft)
            DRAFT=true
            shift
            ;;
        --no-push)
            NO_PUSH=true
            shift
            ;;
        -y|--yes)
            AUTO_YES=true
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        --)
            shift
            while [ $# -gt 0 ]; do
                POSITIONAL+=("$1")
                shift
            done
            ;;
        -*)
            echo "❌ Unknown option: $1"
            usage
            exit 1
            ;;
        *)
            POSITIONAL+=("$1")
            shift
            ;;
    esac
done

if [ ${#POSITIONAL[@]} -eq 0 ] || [ ${#POSITIONAL[@]} -gt 2 ]; then
    usage
    exit 1
fi

PR_NUMBER=${POSITIONAL[0]}
if [ ${#POSITIONAL[@]} -eq 2 ]; then
    TARGET_BRANCH_OVERRIDE=${POSITIONAL[1]}
fi

# Validate PR number is numeric
if [ -z "$PR_NUMBER" ]; then
    echo "❌ PR number is not provided"
    exit 1
fi
if ! [[ "$PR_NUMBER" =~ ^[0-9]+$ ]]; then
    echo "❌ PR number must be numeric"
    exit 1
fi

# Validate pinned SHA format if provided
if [ -n "$EXPECTED_SHA" ]; then
    if ! [[ "$EXPECTED_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
        echo "❌ --sha must be a full 40-character hexadecimal commit SHA"
        exit 1
    fi
    EXPECTED_SHA=$(printf '%s' "$EXPECTED_SHA" | tr '[:upper:]' '[:lower:]')
fi

MIRROR_BRANCH="${MIRROR_BRANCH_OVERRIDE:-community-pr-$PR_NUMBER}"

#
# Check requirements.
#
echo "- Checking requirements"
# Check we are inside a git repository
git rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo "❌ Not inside a git repository."; exit 1; }
# Validate mirror branch name
git check-ref-format --branch "$MIRROR_BRANCH" >/dev/null 2>&1 || { echo "❌ Invalid mirror branch name: $MIRROR_BRANCH"; exit 1; }
# Check gh is installed
gh --version >/dev/null 2>&1 || { echo "❌ gh is not installed. Please install GitHub CLI."; exit 1; }
# Check that user is logged into gh cli
gh auth status >/dev/null 2>&1 || { echo "❌ Not logged into Github CLI. Please login with \`gh auth login\`."; exit 1; }
# Check jq is installed
jq --version >/dev/null 2>&1 || { echo "❌ jq is not installed. Please install jq."; exit 1; }
# Check there are no local unstaged or staged changes
git diff --quiet --exit-code && git diff --cached --quiet --exit-code || { echo "❌ There are local changes. Please commit or stash them."; exit 1; }

# Get current git branch/commit for cleanup
CURRENT_BRANCH=$(git rev-parse --abbrev-ref HEAD)
CURRENT_COMMIT=$(git rev-parse HEAD)
if [ "$CURRENT_BRANCH" = "$MIRROR_BRANCH" ]; then
    echo "❌ Currently checked out on '$MIRROR_BRANCH'. Switch to another branch before running this script."
    exit 1
fi

#
# Fetch PR information.
#
echo "- Fetching PR #$PR_NUMBER details"
PR_DATA=$(gh pr view "$PR_NUMBER" -R "$REPO" --json headRepository,headRepositoryOwner,headRefName,headRefOid,baseRefName,title,number,state,author,labels 2>/dev/null || echo "")
if [ -z "$PR_DATA" ]; then
    echo "❌ PR #$PR_NUMBER not found"
    exit 1
fi

# Parse PR details
PR_STATE=$(echo "$PR_DATA" | jq -r '.state // empty')
if [ "$PR_STATE" != "OPEN" ]; then
    echo "❌ PR #$PR_NUMBER is $PR_STATE (expected OPEN)"
    exit 1
fi

FORK_REPO=$(echo "$PR_DATA" | jq -r '(.headRepository.nameWithOwner | select(. != "" and . != null)) // (if (.headRepositoryOwner.login // "") != "" and (.headRepository.name // "") != "" then .headRepositoryOwner.login + "/" + .headRepository.name else empty end)')
FORK_BRANCH=$(echo "$PR_DATA" | jq -r '.headRefName // empty')
PR_HEAD_SHA=$(echo "$PR_DATA" | jq -r '.headRefOid // empty' | tr '[:upper:]' '[:lower:]')
PR_BASE_BRANCH=$(echo "$PR_DATA" | jq -r '.baseRefName // empty')
PR_TITLE=$(echo "$PR_DATA" | jq -r '.title // empty')
PR_AUTHOR=$(echo "$PR_DATA" | jq -r '.author.login // empty')

if [ -z "$PR_HEAD_SHA" ]; then
    echo "❌ Could not determine head commit SHA for PR #$PR_NUMBER"
    exit 1
fi
if [ -z "$FORK_REPO" ] || [ -z "$FORK_BRANCH" ]; then
    FORK_REF="unknown"
else
    FORK_REF="$FORK_REPO:$FORK_BRANCH"
fi

TARGET_BRANCH="${TARGET_BRANCH_OVERRIDE:-${PR_BASE_BRANCH:-master}}"

if [ -n "$EXPECTED_SHA" ] && [ "$PR_HEAD_SHA" != "$EXPECTED_SHA" ]; then
    echo "❌ PR #$PR_NUMBER head SHA mismatch: expected $EXPECTED_SHA, got $PR_HEAD_SHA"
    echo "   Re-review the updated PR before mirroring."
    exit 1
fi

# Copy applicable labels and ensure 'tag: community' is included (skipping disallowed tool labels)
PR_LABEL_ARGS=()
while IFS= read -r LABEL; do
    if [ -n "$LABEL" ]; then
        PR_LABEL_ARGS+=(--label "$LABEL")
    fi
done < <(echo "$PR_DATA" | jq -r '([.labels[].name | select(. != "Bits AI" and . != "campaigner-automated-change" and . != "type: bug")] + ["tag: community"]) | unique | .[]')

#
# Create mirror branch.
#
echo "- Mirroring PR #$PR_NUMBER ($FORK_REF @ $PR_HEAD_SHA) onto $REPO:$MIRROR_BRANCH (base: $TARGET_BRANCH)"

# Check if mirror branch already exists locally
echo "- Checking if mirror branch $MIRROR_BRANCH already exists locally"
if git show-ref --verify --quiet "refs/heads/$MIRROR_BRANCH" 2>/dev/null; then
    if [ "$AUTO_YES" = true ]; then
        git branch -D "$MIRROR_BRANCH"
    else
        echo -n "Branch $MIRROR_BRANCH already exists locally. Delete it to recreate? (y/n) "
        read -r ANSWER
        if [ "$ANSWER" = "y" ]; then
            git branch -D "$MIRROR_BRANCH"
        else
            echo "Aborting."
            exit 1
        fi
    fi
fi

# Check if mirror branch exists on remote (only when pushing)
REMOTE_HEAD_SHA=""
if [ "$NO_PUSH" = false ]; then
    echo "- Checking if mirror branch $MIRROR_BRANCH already exists on remote"
    LS_REMOTE_RC=0
    REMOTE_REF_LINE=$(git ls-remote --exit-code --heads origin "refs/heads/$MIRROR_BRANCH" 2>/dev/null) || LS_REMOTE_RC=$?
    if [ "$LS_REMOTE_RC" -eq 0 ]; then
        REMOTE_HEAD_SHA=$(printf '%s\n' "$REMOTE_REF_LINE" | awk 'NR==1 { print $1 }')
        if [ "$AUTO_YES" != true ]; then
            echo -n "Branch $MIRROR_BRANCH already exists on remote. Force push over it? (y/n) "
            read -r ANSWER
            if [ "$ANSWER" != "y" ]; then
                echo "Aborting."
                exit 1
            fi
        fi
    elif [ "$LS_REMOTE_RC" -ne 2 ]; then
        echo "❌ Failed to query remote origin for branch $MIRROR_BRANCH (exit $LS_REMOTE_RC)"
        exit 1
    fi
fi

# Fetch target branch and PR head ref directly from origin and verify exact SHA
echo "- Fetching $TARGET_BRANCH and PR #$PR_NUMBER head from origin"
git fetch --quiet origin "+refs/heads/$TARGET_BRANCH:refs/remotes/origin/$TARGET_BRANCH"
git fetch --quiet origin "+refs/pull/$PR_NUMBER/head"
FETCHED_HEAD_SHA=$(git rev-parse FETCH_HEAD | tr '[:upper:]' '[:lower:]')

if [ "$FETCHED_HEAD_SHA" != "$PR_HEAD_SHA" ]; then
    echo "❌ Fetched PR #$PR_NUMBER head ($FETCHED_HEAD_SHA) does not match expected head ($PR_HEAD_SHA)."
    echo "   The PR changed between inspection and fetch; re-review and retry."
    exit 1
fi

if ! git merge-base "origin/$TARGET_BRANCH" "$FETCHED_HEAD_SHA" >/dev/null 2>&1; then
    echo "❌ Could not find a merge base between origin/$TARGET_BRANCH and $FETCHED_HEAD_SHA."
    echo "   If this is a shallow clone, deepen the repository history and retry."
    exit 1
fi

# Get list of commits from the verified git range (avoids REST commit pagination caps and TOCTOU races)
echo "- Getting list of commits from PR"
MERGE_COMMITS=$(git rev-list --merges "origin/$TARGET_BRANCH..$FETCHED_HEAD_SHA")
if [ -n "$MERGE_COMMITS" ]; then
    echo "⚠️  PR #$PR_NUMBER contains merge commit(s). Prefer rebasing the contributor branch onto $TARGET_BRANCH if cherry-picking conflicts."
fi
PR_COMMITS=$(git rev-list --reverse "origin/$TARGET_BRANCH..$FETCHED_HEAD_SHA")
if [ -z "$PR_COMMITS" ]; then
    echo "❌ No commits found in PR #$PR_NUMBER relative to origin/$TARGET_BRANCH"
    exit 1
fi

# Create the mirror branch from target branch (we'll cherry-pick commits)
echo "- Creating mirror branch $MIRROR_BRANCH from origin/$TARGET_BRANCH"
git checkout -b "$MIRROR_BRANCH" "origin/$TARGET_BRANCH"

#
# Mirror commits.
#
# Cherry-pick each commit with signature to ensure all commits are signed
echo "- Cherry-picking and signing commits from PR"
CHERRY_PICK_HEAD_PATH=$(git rev-parse --git-path CHERRY_PICK_HEAD)
for COMMIT in $PR_COMMITS; do
    echo "  - Cherry-picking $COMMIT"
    CHERRY_PICK_ARGS=("-S")
    PARENT_COUNT=$(git rev-list --parents -n 1 "$COMMIT" 2>/dev/null | wc -w)
    if [ "$PARENT_COUNT" -gt 2 ]; then
        CHERRY_PICK_ARGS+=("-m" "1")
    fi
    if ! git cherry-pick "${CHERRY_PICK_ARGS[@]}" "$COMMIT"; then
        if [ -n "$(git ls-files -u)" ]; then
            echo "❌ Conflict while cherry-picking commit $COMMIT"
            echo "   Resolve conflicts on branch '$MIRROR_BRANCH' or abort with: git cherry-pick --abort && git checkout $CURRENT_BRANCH"
            exit 1
        elif [ -f "$CHERRY_PICK_HEAD_PATH" ] && git diff --cached --quiet && git diff --quiet; then
            echo "    (empty commit, skipping)"
            git cherry-pick --skip
        else
            echo "❌ Failed to cherry-pick commit $COMMIT (check commit signing setup or git error above)"
            exit 1
        fi
    fi
done

if [ "$NO_PUSH" = true ]; then
    echo ""
    echo "✅ Prepared local mirror branch $MIRROR_BRANCH for PR #$PR_NUMBER (not pushed)"
    echo "   Original: https://github.com/$REPO/pull/$PR_NUMBER (@$PR_AUTHOR)"
    echo "   Mirrored Head SHA: $FETCHED_HEAD_SHA"
    echo "   Target Branch: $TARGET_BRANCH"
    echo "   Current Branch: $MIRROR_BRANCH"
    echo "   Review with: git log --patch origin/$TARGET_BRANCH..HEAD && git diff --numstat origin/$TARGET_BRANCH...HEAD"
    exit 0
fi

# Push the mirror branch to origin
echo "- Pushing $MIRROR_BRANCH to origin"
git push -u origin "$MIRROR_BRANCH" --no-verify --force-with-lease="refs/heads/$MIRROR_BRANCH:$REMOTE_HEAD_SHA"

#
# Create or update PR.
#
echo "- Checking if PR already exists for branch $MIRROR_BRANCH"
EXISTING_PR_LIST=$(gh pr list -R "$REPO" --head "$MIRROR_BRANCH" --state open --json number,baseRefName,isCrossRepository 2>/dev/null || echo "[]")
EXISTING_PR_DATA=$(printf '%s\n' "$EXISTING_PR_LIST" | jq -c '([.[] | select(.isCrossRepository == false)][0]) // empty' 2>/dev/null || true)
EXISTING_PR=$(printf '%s\n' "$EXISTING_PR_DATA" | jq -r '.number // empty' 2>/dev/null || true)
EXISTING_PR_BASE=$(printf '%s\n' "$EXISTING_PR_DATA" | jq -r '.baseRefName // empty' 2>/dev/null || true)

if [ -n "$EXISTING_PR" ]; then
    MIRROR_PR_URL="https://github.com/$REPO/pull/$EXISTING_PR"
    if [ -n "$EXISTING_PR_BASE" ] && [ "$EXISTING_PR_BASE" != "$TARGET_BRANCH" ]; then
        echo "⚠️  Existing mirror PR #$EXISTING_PR targets '$EXISTING_PR_BASE', but this refresh was built from '$TARGET_BRANCH'."
    fi
    EXISTING_BODY=$(gh pr view "$EXISTING_PR" -R "$REPO" --json body 2>/dev/null | jq -r '.body // empty' 2>/dev/null || true)
    if [ -n "$EXISTING_BODY" ]; then
        if UPDATED_BODY=$(printf '%s\n' "$EXISTING_BODY" | awk -v sha="$FETCHED_HEAD_SHA" '
            BEGIN { updated = 0; has_sha = 0 }
            {
                sub(/\r$/, "")
                lines[NR] = $0
                if ($0 ~ /^\*\*Mirrored Head SHA:\*\*/) has_sha = 1
            }
            END {
                for (i = 1; i <= NR; i++) {
                    if (has_sha && lines[i] ~ /^\*\*Mirrored Head SHA:\*\*/) {
                        print "**Mirrored Head SHA:** " sha
                        updated = 1
                    } else if (!has_sha && !updated && lines[i] ~ /^\*\*Original Branch:\*\*/) {
                        print lines[i]
                        print "**Mirrored Head SHA:** " sha
                        updated = 1
                    } else {
                        print lines[i]
                    }
                }
                if (!updated) exit 1
            }
        '); then
            if gh pr edit "$EXISTING_PR" -R "$REPO" --body "$UPDATED_BODY" >/dev/null 2>&1; then
                echo "- Updated Mirrored Head SHA on existing mirror PR #$EXISTING_PR"
            else
                echo "⚠️  Could not update Mirrored Head SHA on existing mirror PR #$EXISTING_PR"
            fi
        fi
    fi
else
    echo "- Creating new PR for mirror branch $MIRROR_BRANCH"
    if [[ "$PR_TITLE" =~ \[.*\] ]]; then
        echo "⚠️  Original PR title contains '[...]' brackets, which 'Check pull requests' rejects once non-draft."
    fi
    MIRROR_PR_BODY="This PR mirrors the changes from the original community contribution to enable CI testing with maintainer privileges.

**Original PR:** https://github.com/$REPO/pull/$PR_NUMBER
**Original Author:** @$PR_AUTHOR
**Original Branch:** $FORK_REF
**Mirrored Head SHA:** $FETCHED_HEAD_SHA
**Target Branch:** $TARGET_BRANCH

Closes #$PR_NUMBER

---

*This is an automated mirror created to run CI checks. See tooling/mirror-community-pull-request.sh for details.*"

    CREATE_ARGS=(-R "$REPO" --base "$TARGET_BRANCH" --head "$MIRROR_BRANCH" --title "🪞 $PR_NUMBER - $PR_TITLE" --body "$MIRROR_PR_BODY")
    if [ "$DRAFT" = true ]; then
        CREATE_ARGS+=(--draft)
    fi
    if [ ${#PR_LABEL_ARGS[@]} -gt 0 ]; then
        CREATE_ARGS+=("${PR_LABEL_ARGS[@]}")
    fi
    if CREATE_OUTPUT=$(gh pr create "${CREATE_ARGS[@]}" 2>&1); then
        MIRROR_PR_URL=$(printf '%s\n' "$CREATE_OUTPUT" | grep -Eo 'https://github\.com/[^[:space:]]+/pull/[0-9]+' | tail -n 1 || true)
        if [ -n "$MIRROR_PR_URL" ]; then
            echo "- Created mirror PR: $MIRROR_PR_URL"
        else
            echo "- Created mirror PR: $CREATE_OUTPUT"
            MIRROR_PR_URL="https://github.com/$REPO/compare/$TARGET_BRANCH...$MIRROR_BRANCH"
        fi
    else
        echo "⚠️  Failed to create PR automatically: $CREATE_OUTPUT"
        MIRROR_PR_URL="https://github.com/$REPO/compare/$TARGET_BRANCH...$MIRROR_BRANCH"
    fi
fi

echo ""
echo "✅ Successfully mirrored PR #$PR_NUMBER"
echo "   Original: https://github.com/$REPO/pull/$PR_NUMBER (@$PR_AUTHOR)"
echo "   Mirrored Head SHA: $FETCHED_HEAD_SHA"
echo "   Target Branch: $TARGET_BRANCH"
echo "   Mirror: $MIRROR_PR_URL"
echo "   Branch: $REPO:$MIRROR_BRANCH"

#
# Clean up.
#
echo "- Restoring original branch"
if [ "$CURRENT_BRANCH" = "HEAD" ]; then
    git checkout --detach "$CURRENT_COMMIT"
else
    git checkout "$CURRENT_BRANCH"
fi

echo "Done."
