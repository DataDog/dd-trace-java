#!/usr/bin/env bash
# Writes the `ci:` pull request labels to ci_labels.env as PR_CI_LABELS, a comma-separated list of options:
# `ci: <area> <value>` becomes `<area>:<value>`, like `jvm:zulu8`, and `ci: skip` becomes `skip`.
# Labels are best-effort: any lookup failure writes an empty value and exits successfully.

source "$(dirname "$0")/gitlab-utils.sh"

write_options() {
  echo "PR_CI_LABELS=${1}" >ci_labels.env
  exit 0
}

if [ -z "$CI_COMMIT_BRANCH" ]; then
  echo "No branch detected - ignoring ci labels"
  write_options ""
fi

if ! pr_number=$(find_open_pr_number "$CI_COMMIT_BRANCH" 2>&1); then
  echo "Failed to query PR: $pr_number - ignoring ci labels"
  write_options ""
fi
if [ -z "$pr_number" ]; then
  echo "No open PR found for branch $CI_COMMIT_BRANCH - ignoring ci labels"
  write_options ""
fi

if ! labels=$(gh pr view "$pr_number" --repo DataDog/dd-trace-java --json labels --jq '.labels[].name' 2>&1); then
  echo "Failed to query PR #$pr_number labels: $labels - ignoring ci labels"
  write_options ""
fi

options=$(printf '%s\n' "$labels" | sed -n 's/^ci:[[:space:]]*//p' | tr -d ',' | awk '{$1=$1; gsub(/ /, ":"); print}' | paste -sd, -)
echo "PR #$pr_number ci labels: ${options:-no label}"
write_options "$options"
