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
# - Always review the PR diff at a specific commit SHA and base branch/commit before mirroring onto an upstream branch,
#   and pass --sha <sha> --source-base <base> --source-base-sha <base-sha> so the mirrored head and commit range match what you reviewed.
# - Avoid merge commits with the target branch and rebase the contributor's branch instead.
# - Avoid pushing changes directly to the mirror branch as it will be overwritten when rerunning the script.
#
# Usage: mirror-community-pull-request.sh [options] <pr-number> [<target-branch>]

REPO="DataDog/dd-trace-java"
PR_NUMBER=""
TARGET_BRANCH_OVERRIDE=""
TARGET_BRANCH_OVERRIDE_SET=false
EXPECTED_SHA=""
EXPECTED_SHA_SET=false
EXPECTED_SOURCE_BASE=""
EXPECTED_SOURCE_BASE_SET=false
EXPECTED_SOURCE_BASE_SHA=""
EXPECTED_SOURCE_BASE_SHA_SET=false
EXPECTED_TARGET_SHA=""
EXPECTED_TARGET_SHA_SET=false
EXPECTED_LOCAL_SHA=""
EXPECTED_LOCAL_SHA_SET=false
MIRROR_BRANCH_OVERRIDE=""
MIRROR_BRANCH_SET=false
DRAFT=false
NO_PUSH=false
AUTO_YES=false

usage() {
    echo "Usage: $0 [options] <pr-number> [<target-branch>]"
    echo ""
    echo "Arguments:"
    echo "  <pr-number>              PR number to mirror"
    echo "  <target-branch>          Target branch for the mirror (default: the PR's base branch)"
    echo ""
    echo "Options:"
    echo "  --sha <sha>                 Require the PR head commit to match this full 40-char SHA"
    echo "                              (requires --source-base to also pin the reviewed PR base)"
    echo "  --source-base <branch>      Require the PR's base branch to match <branch>"
    echo "  --source-base-sha <sha>     Pin the 40-char ancestor commit of <source-base> used to select PR commits"
    echo "                              (independent of --target-sha; pins the reviewed commit range on mirrors/refreshes)"
    echo "  --target-sha <sha>          Replay onto this exact 40-char ancestor commit of <target-branch>"
    echo "                              (useful to publish the exact replay inspected with --no-push)"
    echo "  --expected-local-sha <sha>  Allow replacing an existing local branch whose tip matches this"
    echo "                              40-char SHA (required with --yes for a custom --branch without"
    echo "                              a verified open mirror PR; printed as Local Mirror SHA by --no-push)"
    echo "  --branch <name>             Override mirror branch name (default: community-pr-<pr-number>)"
    echo "  --draft                     Open a new mirror PR as a draft"
    echo "  --no-push                   Replay commits locally without pushing or opening/updating a PR"
    echo "  -y, --yes                   Overwrite/retarget existing mirror without prompting"
    echo "  -h, --help                  Show this help message"
    echo ""
    echo "This script mirrors a reviewed community PR to an upstream branch so internal CI can run."
    echo "It cherry-picks and signs (-S) each commit onto 'community-pr-<number>' (or --branch)."
}

restore_checkout() {
    echo "- Restoring original branch"
    if [ "$CURRENT_BRANCH" = "HEAD" ]; then
        git checkout --detach "$CURRENT_COMMIT"
    else
        git checkout "$CURRENT_BRANCH"
    fi
}

RESYNCED_MIRROR_SHA=""
RESIGN_ERROR=""

resign_head_for_synchronize() {
    local prior_sha="$1"
    RESYNCED_MIRROR_SHA=""
    RESIGN_ERROR=""

    if [ "$prior_sha" = "$TARGET_BASE_SHA" ]; then
        RESIGN_ERROR="mirror branch has no replayed commit above $TARGET_BASE_SHA to create a synchronize commit"
        return 1
    fi

    local committer_raw_date=""
    local committer_epoch=""
    local committer_tz=""
    committer_raw_date=$(git show --no-show-signature -s --date=raw --format=%cd HEAD 2>/dev/null || echo "")
    if [ -n "$committer_raw_date" ]; then
        read -r committer_epoch committer_tz <<< "$committer_raw_date" || true
    fi
    if ! [[ "$committer_epoch" =~ ^[0-9]+$ ]] || [ -z "$committer_tz" ]; then
        RESIGN_ERROR="could not read committer timestamp to create a synchronize commit"
        return 1
    fi

    local next_committer_epoch=$((committer_epoch + 1))
    if ! GIT_COMMITTER_DATE="${next_committer_epoch} ${committer_tz}" \
        git -c core.hooksPath=/dev/null commit --amend --only -S --no-edit --cleanup=verbatim --quiet; then
        RESIGN_ERROR="failed to create a signed synchronize commit"
        return 1
    fi

    RESYNCED_MIRROR_SHA=$(git rev-parse HEAD | tr '[:upper:]' '[:lower:]')
    if [ "$RESYNCED_MIRROR_SHA" = "$prior_sha" ]; then
        RESIGN_ERROR="amended commit SHA did not change"
        return 1
    fi
    return 0
}

PUSH_REF_STATUS=""
PUSH_ERROR=""

push_mirror_branch_with_lease() {
    local expected_remote_sha="$1"
    local require_update="$2"
    local set_upstream="$3"
    PUSH_REF_STATUS=""
    PUSH_ERROR=""

    local refspec="refs/heads/$MIRROR_BRANCH:refs/heads/$MIRROR_BRANCH"
    local push_args=(push --porcelain)
    if [ "$set_upstream" = true ]; then
        push_args+=(-u)
    fi
    push_args+=(origin "$refspec" --no-verify "--force-with-lease=refs/heads/$MIRROR_BRANCH:$expected_remote_sha")

    local push_output=""
    local push_rc=0
    push_output=$(git "${push_args[@]}") || push_rc=$?
    if [ -n "$push_output" ]; then
        printf '%s\n' "$push_output"
    fi
    if [ "$push_rc" -ne 0 ]; then
        PUSH_ERROR="git push failed (exit $push_rc)"
        return 1
    fi

    PUSH_REF_STATUS=$(printf '%s\n' "$push_output" | PUSH_EXPECTED_REFSPEC="$refspec" awk -F'\t' '
        BEGIN { refspec = ENVIRON["PUSH_EXPECTED_REFSPEC"]; found = 0 }
        !found {
            sub(/\r$/, "")
            if (NF >= 2 && $2 == refspec) {
                found = 1
                if ($1 == " ") print "ff"
                else if ($1 == "+") print "forced"
                else if ($1 == "*") print "new"
                else if ($1 == "=") print "up-to-date"
                else if ($1 == "!") print "rejected"
                else if ($1 == "-") print "deleted"
                else print "unknown:" $1
            }
        }
    ')

    case "$PUSH_REF_STATUS" in
        ff|forced|new)
            return 0
            ;;
        up-to-date)
            if [ "$require_update" = true ]; then
                local head_sha
                head_sha=$(git rev-parse HEAD | tr '[:upper:]' '[:lower:]')
                PUSH_ERROR="push to '$MIRROR_BRANCH' was a no-op ([up to date] at $head_sha, expected remote ${expected_remote_sha:-absent}); remote branch changed before push"
                return 1
            fi
            return 0
            ;;
        *)
            PUSH_ERROR="could not verify push status for '$MIRROR_BRANCH' (status: ${PUSH_REF_STATUS:-missing})"
            return 1
            ;;
    esac
}

#
# Parse arguments.
#
POSITIONAL=()
while [ $# -gt 0 ]; do
    case "$1" in
        --sha)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "❌ Missing value for --sha"
                exit 1
            fi
            EXPECTED_SHA=$2
            EXPECTED_SHA_SET=true
            shift 2
            ;;
        --sha=*)
            EXPECTED_SHA=${1#--sha=}
            if [ -z "$EXPECTED_SHA" ]; then
                echo "❌ Missing value for --sha"
                exit 1
            fi
            EXPECTED_SHA_SET=true
            shift
            ;;
        --source-base)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "❌ Missing value for --source-base"
                exit 1
            fi
            EXPECTED_SOURCE_BASE=$2
            EXPECTED_SOURCE_BASE_SET=true
            shift 2
            ;;
        --source-base=*)
            EXPECTED_SOURCE_BASE=${1#--source-base=}
            if [ -z "$EXPECTED_SOURCE_BASE" ]; then
                echo "❌ Missing value for --source-base"
                exit 1
            fi
            EXPECTED_SOURCE_BASE_SET=true
            shift
            ;;
        --source-base-sha)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "❌ Missing value for --source-base-sha"
                exit 1
            fi
            EXPECTED_SOURCE_BASE_SHA=$2
            EXPECTED_SOURCE_BASE_SHA_SET=true
            shift 2
            ;;
        --source-base-sha=*)
            EXPECTED_SOURCE_BASE_SHA=${1#--source-base-sha=}
            if [ -z "$EXPECTED_SOURCE_BASE_SHA" ]; then
                echo "❌ Missing value for --source-base-sha"
                exit 1
            fi
            EXPECTED_SOURCE_BASE_SHA_SET=true
            shift
            ;;
        --target-sha)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "❌ Missing value for --target-sha"
                exit 1
            fi
            EXPECTED_TARGET_SHA=$2
            EXPECTED_TARGET_SHA_SET=true
            shift 2
            ;;
        --target-sha=*)
            EXPECTED_TARGET_SHA=${1#--target-sha=}
            if [ -z "$EXPECTED_TARGET_SHA" ]; then
                echo "❌ Missing value for --target-sha"
                exit 1
            fi
            EXPECTED_TARGET_SHA_SET=true
            shift
            ;;
        --expected-local-sha)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "❌ Missing value for --expected-local-sha"
                exit 1
            fi
            EXPECTED_LOCAL_SHA=$2
            EXPECTED_LOCAL_SHA_SET=true
            shift 2
            ;;
        --expected-local-sha=*)
            EXPECTED_LOCAL_SHA=${1#--expected-local-sha=}
            if [ -z "$EXPECTED_LOCAL_SHA" ]; then
                echo "❌ Missing value for --expected-local-sha"
                exit 1
            fi
            EXPECTED_LOCAL_SHA_SET=true
            shift
            ;;
        --branch)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "❌ Missing value for --branch"
                exit 1
            fi
            MIRROR_BRANCH_OVERRIDE=$2
            MIRROR_BRANCH_SET=true
            shift 2
            ;;
        --branch=*)
            MIRROR_BRANCH_OVERRIDE=${1#--branch=}
            if [ -z "$MIRROR_BRANCH_OVERRIDE" ]; then
                echo "❌ Missing value for --branch"
                exit 1
            fi
            MIRROR_BRANCH_SET=true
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
    TARGET_BRANCH_OVERRIDE_SET=true
    if [ -z "$TARGET_BRANCH_OVERRIDE" ]; then
        echo "❌ Target branch cannot be empty"
        exit 1
    fi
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

# Validate pinned SHA format if provided, and require --source-base alongside --sha
if [ "$EXPECTED_SHA_SET" = true ]; then
    if ! [[ "$EXPECTED_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
        echo "❌ --sha must be a full 40-character hexadecimal commit SHA"
        exit 1
    fi
    EXPECTED_SHA=$(printf '%s' "$EXPECTED_SHA" | tr '[:upper:]' '[:lower:]')
    if [ "$EXPECTED_SOURCE_BASE_SET" != true ]; then
        echo "❌ --sha requires --source-base <branch> so the reviewed PR base branch is also verified"
        exit 1
    fi
fi

# Validate pinned source base SHA format if provided
if [ "$EXPECTED_SOURCE_BASE_SHA_SET" = true ]; then
    if ! [[ "$EXPECTED_SOURCE_BASE_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
        echo "❌ --source-base-sha must be a full 40-character hexadecimal commit SHA"
        exit 1
    fi
    EXPECTED_SOURCE_BASE_SHA=$(printf '%s' "$EXPECTED_SOURCE_BASE_SHA" | tr '[:upper:]' '[:lower:]')
fi

# Validate pinned target SHA format if provided
if [ "$EXPECTED_TARGET_SHA_SET" = true ]; then
    if ! [[ "$EXPECTED_TARGET_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
        echo "❌ --target-sha must be a full 40-character hexadecimal commit SHA"
        exit 1
    fi
    EXPECTED_TARGET_SHA=$(printf '%s' "$EXPECTED_TARGET_SHA" | tr '[:upper:]' '[:lower:]')
fi

# Validate expected local branch SHA format if provided
if [ "$EXPECTED_LOCAL_SHA_SET" = true ]; then
    if ! [[ "$EXPECTED_LOCAL_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
        echo "❌ --expected-local-sha must be a full 40-character hexadecimal commit SHA"
        exit 1
    fi
    EXPECTED_LOCAL_SHA=$(printf '%s' "$EXPECTED_LOCAL_SHA" | tr '[:upper:]' '[:lower:]')
fi

if [ "$MIRROR_BRANCH_SET" = true ]; then
    MIRROR_BRANCH="$MIRROR_BRANCH_OVERRIDE"
else
    MIRROR_BRANCH="community-pr-$PR_NUMBER"
fi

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
if [ -z "$PR_BASE_BRANCH" ]; then
    echo "❌ Could not determine base branch for PR #$PR_NUMBER"
    exit 1
fi
if [ -z "$FORK_REPO" ] || [ -z "$FORK_BRANCH" ]; then
    FORK_REF="unknown"
else
    FORK_REF="$FORK_REPO:$FORK_BRANCH"
fi

SOURCE_BASE_BRANCH="$PR_BASE_BRANCH"
if [ "$TARGET_BRANCH_OVERRIDE_SET" = true ]; then
    TARGET_BRANCH="$TARGET_BRANCH_OVERRIDE"
else
    TARGET_BRANCH="$SOURCE_BASE_BRANCH"
fi

if [ "$EXPECTED_SOURCE_BASE_SET" = true ] && [ "$SOURCE_BASE_BRANCH" != "$EXPECTED_SOURCE_BASE" ]; then
    echo "❌ PR #$PR_NUMBER base branch mismatch: expected $EXPECTED_SOURCE_BASE, got $SOURCE_BASE_BRANCH"
    echo "   Re-review the updated PR before mirroring."
    exit 1
fi

if [ "$EXPECTED_SHA_SET" = true ] && [ "$PR_HEAD_SHA" != "$EXPECTED_SHA" ]; then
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
# Pre-flight checks on existing remote branch and existing mirror PR (before modifying branches or pushing).
#
REMOTE_HEAD_SHA=""
EXISTING_PR=""
EXISTING_PR_BASE=""
EXISTING_BODY=""
if [ "$NO_PUSH" = false ]; then
    echo "- Checking if mirror branch $MIRROR_BRANCH already exists on remote"
    LS_REMOTE_RC=0
    REMOTE_REF_LINE=$(git ls-remote --exit-code --heads origin "refs/heads/$MIRROR_BRANCH" 2>/dev/null) || LS_REMOTE_RC=$?
    if [ "$LS_REMOTE_RC" -eq 0 ]; then
        REMOTE_HEAD_SHA=$(printf '%s\n' "$REMOTE_REF_LINE" | awk 'NR==1 { print $1 }' | tr '[:upper:]' '[:lower:]')
    elif [ "$LS_REMOTE_RC" -ne 2 ]; then
        echo "❌ Failed to query remote origin for branch $MIRROR_BRANCH (exit $LS_REMOTE_RC)"
        exit 1
    fi

    echo "- Checking if PR already exists for branch $MIRROR_BRANCH"
    if ! EXISTING_PR_LIST=$(gh pr list -R "$REPO" --head "$MIRROR_BRANCH" --state open --json number,baseRefName,isCrossRepository 2>/dev/null); then
        echo "❌ Failed to query existing pull requests for branch $MIRROR_BRANCH"
        exit 1
    fi
    EXISTING_PR_COUNT=$(printf '%s\n' "$EXISTING_PR_LIST" | jq '[.[] | select(.isCrossRepository == false)] | length')
    if [ "$EXISTING_PR_COUNT" -gt 1 ]; then
        echo "❌ Multiple open pull requests found for branch '$MIRROR_BRANCH'; resolve manually before refreshing."
        exit 1
    fi
    if [ "$EXISTING_PR_COUNT" -eq 1 ]; then
        EXISTING_PR_DATA=$(printf '%s\n' "$EXISTING_PR_LIST" | jq -c '[.[] | select(.isCrossRepository == false)][0]')
        EXISTING_PR=$(printf '%s\n' "$EXISTING_PR_DATA" | jq -r '.number // empty')
        EXISTING_PR_BASE=$(printf '%s\n' "$EXISTING_PR_DATA" | jq -r '.baseRefName // empty')

        if ! EXISTING_PR_VIEW=$(gh pr view "$EXISTING_PR" -R "$REPO" --json body 2>/dev/null); then
            echo "❌ Failed to read body of existing mirror PR #$EXISTING_PR before pushing"
            exit 1
        fi
        EXISTING_BODY=$(printf '%s\n' "$EXISTING_PR_VIEW" | jq -r '.body // empty')
        if [ -z "$EXISTING_BODY" ]; then
            echo "❌ Existing open PR #$EXISTING_PR for branch '$MIRROR_BRANCH' has an empty body; refusing to overwrite."
            exit 1
        fi
        if ! printf '%s\n' "$EXISTING_BODY" | awk -v expected_url="https://github.com/$REPO/pull/$PR_NUMBER" '
            BEGIN { target = tolower(expected_url); found = 0 }
            {
                sub(/\r$/, "")
                if ($0 ~ /^\*\*Original PR:\*\*[[:space:]]*/) {
                    val = $0
                    sub(/^\*\*Original PR:\*\*[[:space:]]*/, "", val)
                    sub(/[[:space:]]*$/, "", val)
                    if (tolower(val) == target) found = 1
                }
            }
            END { exit(found ? 0 : 1) }
        '; then
            echo "❌ Existing open PR #$EXISTING_PR for branch '$MIRROR_BRANCH' does not reference PR #$PR_NUMBER as its Original PR; refusing to overwrite."
            exit 1
        fi
    fi

    if [ "$MIRROR_BRANCH_SET" = true ] && [ -n "$REMOTE_HEAD_SHA" ] && [ -z "$EXISTING_PR" ] && [ "$AUTO_YES" = true ]; then
        echo "❌ Remote branch '$MIRROR_BRANCH' already exists with no open mirror PR to verify ownership. Re-run without --yes to confirm the overwrite."
        exit 1
    fi

    if [ -n "$REMOTE_HEAD_SHA" ] && [ "$AUTO_YES" != true ]; then
        if [ "$MIRROR_BRANCH_SET" = true ] && [ -z "$EXISTING_PR" ]; then
            echo -n "Branch $MIRROR_BRANCH already exists on remote with no open mirror PR to verify ownership. Force push over it? (y/n) "
        else
            echo -n "Branch $MIRROR_BRANCH already exists on remote. Force push over it? (y/n) "
        fi
        read -r ANSWER
        if [ "$ANSWER" != "y" ]; then
            echo "Aborting."
            exit 1
        fi
    fi

    if [ -n "$EXISTING_PR" ] && [ -n "$EXISTING_PR_BASE" ] && [ "$EXISTING_PR_BASE" != "$TARGET_BRANCH" ] && [ "$AUTO_YES" != true ]; then
        echo -n "Existing mirror PR #$EXISTING_PR targets '$EXISTING_PR_BASE', not '$TARGET_BRANCH'. Retarget it to '$TARGET_BRANCH'? (y/n) "
        read -r ANSWER
        if [ "$ANSWER" != "y" ]; then
            echo "Aborting."
            exit 1
        fi
    fi
fi

#
# Create mirror branch.
#
echo "- Mirroring PR #$PR_NUMBER ($FORK_REF @ $PR_HEAD_SHA, source base: $SOURCE_BASE_BRANCH) onto $REPO:$MIRROR_BRANCH (target: $TARGET_BRANCH)"

# Fetch target branch, source base branch (when different), and PR head ref directly from origin and verify exact SHA
echo "- Fetching $TARGET_BRANCH and PR #$PR_NUMBER head from origin"
git fetch --quiet origin "+refs/heads/$TARGET_BRANCH:refs/remotes/origin/$TARGET_BRANCH"
if [ "$SOURCE_BASE_BRANCH" != "$TARGET_BRANCH" ]; then
    echo "- Fetching source base branch $SOURCE_BASE_BRANCH from origin"
    git fetch --quiet origin "+refs/heads/$SOURCE_BASE_BRANCH:refs/remotes/origin/$SOURCE_BASE_BRANCH"
fi
git fetch --quiet origin "+refs/pull/$PR_NUMBER/head"
FETCHED_HEAD_SHA=$(git rev-parse FETCH_HEAD | tr '[:upper:]' '[:lower:]')

if [ "$FETCHED_HEAD_SHA" != "$PR_HEAD_SHA" ]; then
    echo "❌ Fetched PR #$PR_NUMBER head ($FETCHED_HEAD_SHA) does not match expected head ($PR_HEAD_SHA)."
    echo "   The PR changed between inspection and fetch; re-review and retry."
    exit 1
fi

if [ "$EXPECTED_SOURCE_BASE_SHA_SET" = true ]; then
    if ! git cat-file -e "${EXPECTED_SOURCE_BASE_SHA}^{commit}" 2>/dev/null; then
        echo "❌ Source base commit $EXPECTED_SOURCE_BASE_SHA was not found in local repository history."
        echo "   If this is a shallow clone, deepen the repository history and retry."
        exit 1
    fi
    if ! git merge-base --is-ancestor "$EXPECTED_SOURCE_BASE_SHA" "origin/$SOURCE_BASE_BRANCH" 2>/dev/null; then
        echo "❌ Source base commit $EXPECTED_SOURCE_BASE_SHA is not an ancestor of origin/$SOURCE_BASE_BRANCH."
        exit 1
    fi
    SOURCE_BASE_SHA="$EXPECTED_SOURCE_BASE_SHA"
else
    SOURCE_BASE_SHA=$(git rev-parse "origin/$SOURCE_BASE_BRANCH" | tr '[:upper:]' '[:lower:]')
fi

if [ "$EXPECTED_TARGET_SHA_SET" = true ]; then
    if ! git cat-file -e "${EXPECTED_TARGET_SHA}^{commit}" 2>/dev/null; then
        echo "❌ Target base commit $EXPECTED_TARGET_SHA was not found in local repository history."
        echo "   If this is a shallow clone, deepen the repository history and retry."
        exit 1
    fi
    if ! git merge-base --is-ancestor "$EXPECTED_TARGET_SHA" "origin/$TARGET_BRANCH" 2>/dev/null; then
        echo "❌ Target base commit $EXPECTED_TARGET_SHA is not an ancestor of origin/$TARGET_BRANCH."
        exit 1
    fi
    TARGET_BASE_SHA="$EXPECTED_TARGET_SHA"
else
    TARGET_BASE_SHA=$(git rev-parse "origin/$TARGET_BRANCH" | tr '[:upper:]' '[:lower:]')
fi

if ! git merge-base "$SOURCE_BASE_SHA" "$FETCHED_HEAD_SHA" >/dev/null 2>&1; then
    echo "❌ Could not find a merge base between $SOURCE_BASE_SHA and $FETCHED_HEAD_SHA."
    echo "   If this is a shallow clone, deepen the repository history and retry."
    exit 1
fi

# Get list of commits from the verified git range against the PR's original base commit
echo "- Getting list of commits from PR (against $SOURCE_BASE_BRANCH @ $SOURCE_BASE_SHA)"
MERGE_COMMITS=$(git rev-list --merges "$SOURCE_BASE_SHA..$FETCHED_HEAD_SHA")
if [ -n "$MERGE_COMMITS" ]; then
    echo "⚠️  PR #$PR_NUMBER contains merge commit(s). Prefer rebasing the contributor branch onto $SOURCE_BASE_BRANCH if cherry-picking conflicts."
fi
PR_COMMITS=$(git rev-list --topo-order --reverse "$SOURCE_BASE_SHA..$FETCHED_HEAD_SHA")
if [ -z "$PR_COMMITS" ]; then
    echo "❌ No commits found in PR #$PR_NUMBER relative to $SOURCE_BASE_SHA"
    exit 1
fi

# Check if mirror branch already exists locally (only after pins and commit range are validated so a rejected publish keeps any local preview branch intact)
echo "- Checking if mirror branch $MIRROR_BRANCH already exists locally"
PRIOR_LOCAL_BRANCH_SHA=""
if git show-ref --verify --quiet "refs/heads/$MIRROR_BRANCH" 2>/dev/null; then
    PRIOR_LOCAL_BRANCH_SHA=$(git rev-parse "refs/heads/$MIRROR_BRANCH" | tr '[:upper:]' '[:lower:]')
    if [ "$EXPECTED_LOCAL_SHA_SET" = true ] && [ "$PRIOR_LOCAL_BRANCH_SHA" != "$EXPECTED_LOCAL_SHA" ]; then
        echo "❌ Local branch '$MIRROR_BRANCH' tip ($PRIOR_LOCAL_BRANCH_SHA) does not match --expected-local-sha ($EXPECTED_LOCAL_SHA)."
        exit 1
    fi
    if [ "$MIRROR_BRANCH_SET" = true ] && [ -z "$EXISTING_PR" ] && [ "$EXPECTED_LOCAL_SHA_SET" != true ]; then
        if [ "$AUTO_YES" = true ]; then
            echo "❌ Local custom branch '$MIRROR_BRANCH' already exists ($PRIOR_LOCAL_BRANCH_SHA) with no open mirror PR to verify ownership."
            echo "   Inspect it first, then re-run without --yes to confirm replacing it or pass --expected-local-sha <sha> with the inspected tip."
            exit 1
        fi
        echo -n "Custom branch $MIRROR_BRANCH already exists locally ($PRIOR_LOCAL_BRANCH_SHA) with no open mirror PR to verify ownership. Delete it to recreate? (y/n) "
        read -r ANSWER
        if [ "$ANSWER" = "y" ]; then
            git branch -D "$MIRROR_BRANCH"
        else
            echo "Aborting."
            exit 1
        fi
    elif [ "$AUTO_YES" = true ]; then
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
elif [ "$EXPECTED_LOCAL_SHA_SET" = true ]; then
    echo "❌ --expected-local-sha ($EXPECTED_LOCAL_SHA) was provided, but local branch '$MIRROR_BRANCH' does not exist."
    exit 1
fi

# Create the mirror branch from target base commit (we'll cherry-pick commits)
echo "- Creating mirror branch $MIRROR_BRANCH from $TARGET_BRANCH ($TARGET_BASE_SHA)"
git checkout -b "$MIRROR_BRANCH" "$TARGET_BASE_SHA"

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
    if ! git -c core.hooksPath=/dev/null -c commit.cleanup=verbatim cherry-pick "${CHERRY_PICK_ARGS[@]}" "$COMMIT"; then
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

REPLAYED_HEAD_SHA=$(git rev-parse HEAD | tr '[:upper:]' '[:lower:]')
if [ "$REPLAYED_HEAD_SHA" = "$TARGET_BASE_SHA" ]; then
    echo "❌ Empty replay: all commits from PR #$PR_NUMBER were skipped on $TARGET_BRANCH ($TARGET_BASE_SHA); destination already contains these changes."
    echo "   Stopping before modifying any remote branch or pull request."
    restore_checkout
    if [ -n "$PRIOR_LOCAL_BRANCH_SHA" ]; then
        git branch -f "$MIRROR_BRANCH" "$PRIOR_LOCAL_BRANCH_SHA" >/dev/null
    else
        git branch -D "$MIRROR_BRANCH" >/dev/null
    fi
    exit 1
fi

if [ "$NO_PUSH" = true ]; then
    echo ""
    echo "✅ Prepared local mirror branch $MIRROR_BRANCH for PR #$PR_NUMBER (not pushed)"
    echo "   Original: https://github.com/$REPO/pull/$PR_NUMBER (@$PR_AUTHOR)"
    echo "   Original Base: $SOURCE_BASE_BRANCH"
    echo "   Source Base SHA: $SOURCE_BASE_SHA"
    echo "   Mirrored Head SHA: $FETCHED_HEAD_SHA"
    echo "   Target Branch: $TARGET_BRANCH"
    echo "   Target Base SHA: $TARGET_BASE_SHA"
    echo "   Local Mirror SHA: $REPLAYED_HEAD_SHA"
    echo "   Current Branch: $MIRROR_BRANCH"
    echo "   Review with: git log --patch $TARGET_BASE_SHA..HEAD && git diff --numstat $TARGET_BASE_SHA...HEAD"
    if [ "$MIRROR_BRANCH_SET" = true ]; then
        echo "   Publish this exact replay by switching off '$MIRROR_BRANCH' and re-running without --no-push, adding --source-base-sha $SOURCE_BASE_SHA --target-sha $TARGET_BASE_SHA --expected-local-sha $REPLAYED_HEAD_SHA (keeping any <target-branch> / --branch overrides)"
    else
        echo "   Publish this exact replay by switching off '$MIRROR_BRANCH' and re-running without --no-push, adding --source-base-sha $SOURCE_BASE_SHA --target-sha $TARGET_BASE_SHA (keeping any <target-branch> override)"
    fi
    exit 0
fi

# Push the mirror branch to origin first using --force-with-lease so a rejected
# concurrent refresh never modifies an existing mirror PR's base or body.
PUSHED_MIRROR_SHA="$REPLAYED_HEAD_SHA"
if [ -n "$EXISTING_PR" ] && [ -n "$REMOTE_HEAD_SHA" ] && [ "$PUSHED_MIRROR_SHA" = "$REMOTE_HEAD_SHA" ]; then
    # If a refresh/retry replays to the exact SHA already on the remote branch
    # (for example, retrying after a partial retarget whose second push failed,
    # with a fixed GIT_COMMITTER_DATE and deterministic signing), git push would
    # be a no-op and GitHub would not emit pull_request synchronize. Re-sign HEAD
    # with a +1s committer timestamp so the push always advances the remote branch
    # and triggers CI against the PR's current base.
    echo "- Replayed head matches existing remote commit ($PUSHED_MIRROR_SHA); re-signing HEAD to trigger pull_request synchronize"
    if ! resign_head_for_synchronize "$PUSHED_MIRROR_SHA"; then
        echo "❌ Cannot trigger pull_request synchronize on '$MIRROR_BRANCH': $RESIGN_ERROR"
        restore_checkout
        exit 1
    fi
    PUSHED_MIRROR_SHA="$RESYNCED_MIRROR_SHA"
fi
REQUIRE_PUSH_UPDATE=true
if [ -z "$EXISTING_PR" ] && [ -n "$REMOTE_HEAD_SHA" ] && [ "$PUSHED_MIRROR_SHA" = "$REMOTE_HEAD_SHA" ]; then
    # Retrying PR creation after a branch push already landed at the same SHA:
    # gh pr create will emit pull_request opened, so an up-to-date push is valid.
    REQUIRE_PUSH_UPDATE=false
fi
echo "- Pushing $MIRROR_BRANCH to origin"
if ! push_mirror_branch_with_lease "$REMOTE_HEAD_SHA" "$REQUIRE_PUSH_UPDATE" true; then
    echo "❌ Failed to push '$MIRROR_BRANCH' to origin: $PUSH_ERROR"
    restore_checkout
    exit 1
fi

#
# Create or update PR.
#
PR_OP_FAILED=false
PR_OP_ERROR=""
if [ -n "$EXISTING_PR" ]; then
    MIRROR_PR_URL="https://github.com/$REPO/pull/$EXISTING_PR"
    if ! FRESH_PR_VIEW=$(gh pr view "$EXISTING_PR" -R "$REPO" --json state,baseRefName,body 2>/dev/null); then
        PR_OP_FAILED=true
        PR_OP_ERROR="Failed to re-read existing mirror PR #$EXISTING_PR before updating metadata"
        echo "❌ $PR_OP_ERROR"
    else
        FRESH_PR_STATE=$(printf '%s\n' "$FRESH_PR_VIEW" | jq -r '.state // empty')
        FRESH_PR_BASE=$(printf '%s\n' "$FRESH_PR_VIEW" | jq -r '.baseRefName // empty')
        FRESH_EXISTING_BODY=$(printf '%s\n' "$FRESH_PR_VIEW" | jq -r '.body // empty')
        CURRENT_PR_BASE="${FRESH_PR_BASE:-$EXISTING_PR_BASE}"
        if [ -n "$FRESH_PR_STATE" ] && [ "$FRESH_PR_STATE" != "OPEN" ]; then
            PR_OP_FAILED=true
            PR_OP_ERROR="Existing mirror PR #$EXISTING_PR is $FRESH_PR_STATE (expected OPEN) after push"
            echo "❌ $PR_OP_ERROR"
        elif [ -z "$FRESH_EXISTING_BODY" ]; then
            PR_OP_FAILED=true
            PR_OP_ERROR="Existing mirror PR #$EXISTING_PR returned an empty body before updating metadata"
            echo "❌ $PR_OP_ERROR"
        elif UPDATED_BODY=$(printf '%s\n' "$FRESH_EXISTING_BODY" | awk \
            -v orig_base="$SOURCE_BASE_BRANCH" \
            -v sha="$FETCHED_HEAD_SHA" \
            -v target="$TARGET_BRANCH" '
            BEGIN {
                has_orig_base = 0; has_sha = 0; has_target = 0
                anchor_branch = 0; anchor_pr = 0
                wrote_base = 0; wrote_sha = 0; wrote_target = 0
            }
            {
                sub(/\r$/, "")
                lines[NR] = $0
                if ($0 ~ /^\*\*Original Base:\*\*/) has_orig_base = 1
                if ($0 ~ /^\*\*Mirrored Head SHA:\*\*/) has_sha = 1
                if ($0 ~ /^\*\*Target Branch:\*\*/) has_target = 1
                if (!anchor_branch && $0 ~ /^\*\*Original Branch:\*\*/) anchor_branch = NR
                if (!anchor_pr && $0 ~ /^\*\*Original PR:\*\*/) anchor_pr = NR
            }
            END {
                insert_anchor = anchor_branch > 0 ? anchor_branch : anchor_pr
                if (insert_anchor == 0) exit 1
                for (i = 1; i <= NR; i++) {
                    if (lines[i] ~ /^\*\*Original Base:\*\*/) {
                        if (!wrote_base) {
                            print "**Original Base:** " orig_base
                            wrote_base = 1
                        }
                    } else if (lines[i] ~ /^\*\*Mirrored Head SHA:\*\*/) {
                        if (!wrote_sha) {
                            print "**Mirrored Head SHA:** " sha
                            wrote_sha = 1
                            if (!has_target && !wrote_target) {
                                print "**Target Branch:** " target
                                wrote_target = 1
                            }
                        }
                    } else if (lines[i] ~ /^\*\*Target Branch:\*\*/) {
                        if (!wrote_target) {
                            print "**Target Branch:** " target
                            wrote_target = 1
                        }
                    } else {
                        print lines[i]
                        if (i == insert_anchor) {
                            if (!has_orig_base && !wrote_base) {
                                print "**Original Base:** " orig_base
                                wrote_base = 1
                            }
                            if (!has_sha && !wrote_sha) {
                                print "**Mirrored Head SHA:** " sha
                                wrote_sha = 1
                            }
                            if (!has_target && !has_sha && !wrote_target) {
                                print "**Target Branch:** " target
                                wrote_target = 1
                            }
                        }
                    }
                }
                if (!wrote_base || !wrote_sha || !wrote_target) exit 1
            }
        '); then
            POST_PUSH_LS_RC=0
            POST_PUSH_REMOTE_LINE=$(git ls-remote --exit-code --heads origin "refs/heads/$MIRROR_BRANCH" 2>/dev/null) || POST_PUSH_LS_RC=$?
            POST_PUSH_REMOTE_SHA=""
            if [ "$POST_PUSH_LS_RC" -eq 0 ]; then
                POST_PUSH_REMOTE_SHA=$(printf '%s\n' "$POST_PUSH_REMOTE_LINE" | awk 'NR==1 { print $1 }' | tr '[:upper:]' '[:lower:]')
            fi
            if [ "$POST_PUSH_LS_RC" -ne 0 ] || [ "$POST_PUSH_REMOTE_SHA" != "$PUSHED_MIRROR_SHA" ]; then
                PR_OP_FAILED=true
                PR_OP_ERROR="Remote branch '$MIRROR_BRANCH' changed or could not be verified after push (expected $PUSHED_MIRROR_SHA, got ${POST_PUSH_REMOTE_SHA:-unverified}); skipping PR #$EXISTING_PR update to avoid overwriting a newer refresh"
                echo "❌ $PR_OP_ERROR"
            elif [ "$AUTO_YES" != true ] && [ -n "$CURRENT_PR_BASE" ] && [ "$CURRENT_PR_BASE" != "$TARGET_BRANCH" ] && [ "$CURRENT_PR_BASE" != "$EXISTING_PR_BASE" ]; then
                PR_OP_FAILED=true
                PR_OP_ERROR="Existing mirror PR #$EXISTING_PR changed base from '$EXISTING_PR_BASE' to '$CURRENT_PR_BASE' during refresh; skipping PR update without confirmation"
                echo "❌ $PR_OP_ERROR"
            else
                EDIT_ARGS=("$EXISTING_PR" -R "$REPO" --body "$UPDATED_BODY")
                RETARGETING_PR=false
                if [ -n "$CURRENT_PR_BASE" ] && [ "$CURRENT_PR_BASE" != "$TARGET_BRANCH" ]; then
                    echo "- Retargeting existing mirror PR #$EXISTING_PR base from $CURRENT_PR_BASE to $TARGET_BRANCH and updating metadata"
                    EDIT_ARGS+=(--base "$TARGET_BRANCH")
                    RETARGETING_PR=true
                fi
                if gh pr edit "${EDIT_ARGS[@]}" >/dev/null 2>&1; then
                    if [ "$RETARGETING_PR" = true ]; then
                        echo "- Retargeted existing mirror PR #$EXISTING_PR to $TARGET_BRANCH and updated mirror metadata"
                        # The initial push ran while the PR still pointed at the old base, and
                        # pull_request workflows with default activity types (e.g. Run system tests)
                        # do not re-trigger on base edits. Re-sign HEAD with a +1s committer timestamp
                        # and push with --force-with-lease pinned to PUSHED_MIRROR_SHA so GitHub emits
                        # a pull_request synchronize event against the new base without clobbering a
                        # newer concurrent refresh.
                        echo "- Re-pushing signed head on $MIRROR_BRANCH to trigger pull_request synchronize checks against $TARGET_BRANCH"
                        if ! resign_head_for_synchronize "$PUSHED_MIRROR_SHA"; then
                            PR_OP_FAILED=true
                            PR_OP_ERROR="Retargeted existing mirror PR #$EXISTING_PR to '$TARGET_BRANCH', but $RESIGN_ERROR to re-trigger system tests against '$TARGET_BRANCH'"
                            echo "❌ $PR_OP_ERROR"
                        elif ! push_mirror_branch_with_lease "$PUSHED_MIRROR_SHA" true false; then
                            PR_OP_FAILED=true
                            PR_OP_ERROR="Retargeted existing mirror PR #$EXISTING_PR to '$TARGET_BRANCH', but failed to push synchronize commit to re-trigger system tests against '$TARGET_BRANCH' ($PUSH_ERROR)"
                            echo "❌ $PR_OP_ERROR"
                        else
                            echo "- Triggered pull_request synchronize on $MIRROR_BRANCH ($RESYNCED_MIRROR_SHA) against $TARGET_BRANCH"
                        fi
                    else
                        echo "- Updated mirror metadata on existing mirror PR #$EXISTING_PR"
                    fi
                else
                    PR_OP_FAILED=true
                    if [ "$RETARGETING_PR" = true ]; then
                        PR_OP_ERROR="Failed to retarget existing mirror PR #$EXISTING_PR to '$TARGET_BRANCH' and update body metadata"
                    else
                        PR_OP_ERROR="Failed to update body metadata on existing mirror PR #$EXISTING_PR"
                    fi
                    echo "❌ $PR_OP_ERROR"
                fi
            fi
        else
            PR_OP_FAILED=true
            PR_OP_ERROR="Could not update mirror metadata markers in existing mirror PR #$EXISTING_PR body"
            echo "❌ $PR_OP_ERROR"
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
**Original Base:** $SOURCE_BASE_BRANCH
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
        PR_OP_FAILED=true
        PR_OP_ERROR="Failed to create mirror PR automatically: $CREATE_OUTPUT"
        echo "❌ $PR_OP_ERROR"
        MIRROR_PR_URL="https://github.com/$REPO/compare/$TARGET_BRANCH...$MIRROR_BRANCH"
    fi
fi

#
# Clean up.
#
restore_checkout

if [ "$PR_OP_FAILED" = true ]; then
    echo ""
    echo "❌ Partial failure while mirroring PR #$PR_NUMBER: branch $REPO:$MIRROR_BRANCH was pushed, but PR base/metadata could not be created/updated."
    echo "   Error: $PR_OP_ERROR"
    echo "   Original: https://github.com/$REPO/pull/$PR_NUMBER (@$PR_AUTHOR)"
    echo "   Original Base: $SOURCE_BASE_BRANCH"
    echo "   Mirrored Head SHA: $FETCHED_HEAD_SHA"
    echo "   Target Branch: $TARGET_BRANCH"
    echo "   Mirror: $MIRROR_PR_URL"
    exit 1
fi

echo ""
echo "✅ Successfully mirrored PR #$PR_NUMBER"
echo "   Original: https://github.com/$REPO/pull/$PR_NUMBER (@$PR_AUTHOR)"
echo "   Original Base: $SOURCE_BASE_BRANCH"
echo "   Mirrored Head SHA: $FETCHED_HEAD_SHA"
echo "   Target Branch: $TARGET_BRANCH"
echo "   Mirror: $MIRROR_PR_URL"
echo "   Branch: $REPO:$MIRROR_BRANCH"
echo "Done."
