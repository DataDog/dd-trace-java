#!/usr/bin/env bash
# Applies the `ci:` pull request labels to the current GitLab pipeline.
#
# GitLab evaluates job rules when it creates a pipeline, before PR labels can be read. On branches, the optional test
# jobs are therefore created as manual jobs, and this script starts the ones selected by the labels, or cancels the
# pipeline for `ci: skip`.
#
# Labels are passed as `<area>:<value>` options (`ci: jvm zulu8` is `jvm:zulu8`, `ci: skip` is `skip`):
#   ci: skip           Cancel the pipeline.
#   ci: jvm all        Add every JVM (arm64 Java 11 JVMs still need `ci: jvm 11`, as they are slow).
#   ci: jvm <testJvm>  Add a JVM, named as in the testJvm matrix.
#   ci: arch arm64     Also run the arm64 tests, on the default JVMs and the added ones.
#   ci: tests flaky    Run the flaky tests.
# The `ci: tests rerun`, `ci: cache skip` and `ci: logs debug` labels are read by the job scripts, which get
# PR_CI_LABELS by needing fetch_ci_labels.
#
# Usage:
#   ci_labels.sh fetch   Write the PR labels to ci_labels.env as PR_CI_LABELS. Never fails: errors mean no labels.
#   ci_labels.sh apply   Cancel the pipeline or start the selected manual jobs.
#   ci_labels.sh verify  Fail if any started amd64 job failed, as started jobs are allowed to fail.
#
# Environment:
#   PR_CI_LABELS      Comma-separated options, written by `fetch` (read by `apply` and `verify`).
#   GITLAB_API_TOKEN  GitLab token allowed to cancel pipelines and play jobs (only read with labels).
#   CI_API_V4_URL, CI_PROJECT_ID, CI_PIPELINE_ID, CI_COMMIT_BRANCH  Predefined GitLab variables.
# Requires curl and jq, and an authenticated gh CLI for `fetch`.

set -uo pipefail

POLL_INTERVAL_SECONDS=30
POLL_TIMEOUT_SECONDS=$((60 * 60))

# jq definitions for the job selection, applied to GitLab jobs with $options, the array of options.
# shellcheck disable=SC2016
JQ_SELECTION='
  # The options read by the job scripts instead of this script.
  def known_options: ["skip", "jvm:all", "arch:arm64", "tests:flaky", "tests:rerun", "cache:skip", "logs:debug"];
  # The arm64 JVMs started by `ci: arch arm64` without `ci: jvm` labels, for every arm64 job. The graalvm entries cover
  # test_smoke_graalvm_arm64, and Java 11 is opt-in as the .test_job_arm64 rules only make it manual.
  def arm64_default_jvms: ["17", "21", "25", "tip", "graalvm17", "graalvm21", "graalvm25"];
  def option($name): any($options[]; . == $name);
  # Strips the matrix and parallel suffixes: "test_base: [zulu8, 1/4]" and "test_flaky_inst 1/6" give the job name.
  def base_name: sub(":.*$"; "") | sub("\\s+[0-9]+/[0-9]+$"; "");
  # The first matrix variable, which is testJvm for test jobs: "test_base: [zulu8, 1/4]" gives "zulu8", or null.
  def test_jvm: [capture("\\[(?<jvm>[^,\\]]*)") | .jvm | gsub("^\\s+|\\s+$"; "")] | first;
  def is_test: .stage == "tests" or .stage == "tests-arm64";
  def is_flaky: base_name | IN("test_flaky", "test_flaky_inst");
  # JVM labels add JVMs to the default ones. Jobs that already run are selected too: they are never manual, so they
  # are neither started nor checked by verify.
  def is_selected:
    (.name | test_jvm) as $jvm
    | if (is_test | not) then false
      elif .stage == "tests-arm64" and (option("arch:arm64") | not) then false
      elif (.name | is_flaky) then option("tests:flaky")
      elif $jvm == null then false
      elif option("jvm:" + $jvm) then true
      elif .stage == "tests-arm64" and ($jvm | IN(arm64_default_jvms[])) then true
      elif .stage == "tests-arm64" and ($jvm | endswith("11")) and (option("jvm:11") | not) then false
      else option("jvm:all")
      end;
'

# Prints the options of PR_CI_LABELS as a JSON array.
parse_options() {
  jq -cnR --arg value "${PR_CI_LABELS:-}" '$value | split(",") | map(gsub("^\\s+|\\s+$"; "") | select(. != ""))'
}

# Applies a jq filter, with the selection definitions, to the jobs read from stdin.
# @param $1 the jq filter
select_jobs() {
  jq -r --argjson options "$OPTIONS" "$JQ_SELECTION $1"
}

# Sends a GitLab API request for the current project, printing the response body. Overridden by the tests.
# Writes the next page number of paginated responses to $NEXT_PAGE_FILE.
# @param $1 the HTTP method
# @param $2 the path relative to the project API URL
gitlab_api() {
  local headers
  headers=$(mktemp)
  # --globoff, as curl would read the brackets of scope[] as a URL range.
  curl -fsS --globoff --retry 3 --retry-delay 2 --max-time 60 -X "$1" -H "PRIVATE-TOKEN: $GITLAB_API_TOKEN" \
    -D "$headers" "$CI_API_V4_URL/projects/$CI_PROJECT_ID/$2"
  local status=$?
  grep -i '^x-next-page:' "$headers" | tr -dc '0-9' >"$NEXT_PAGE_FILE"
  rm -f "$headers"
  return $status
}

# Prints the latest attempt of each pipeline job as a JSON array.
# @param $@ the job statuses to list, or every status if none
list_jobs() {
  local scopes="" scope page=1 pages=()
  for scope in "$@"; do
    scopes+="&scope[]=$scope"
  done
  while [ -n "$page" ]; do
    pages+=("$(gitlab_api GET "pipelines/$CI_PIPELINE_ID/jobs?per_page=100&page=$page$scopes")") || return 1
    page=$(cat "$NEXT_PAGE_FILE")
  done
  printf '%s\n' "${pages[@]}" | jq -cs 'add // []'
}

# Writes the PR labels to ci_labels.env, as `ci: <area> <value>` becomes `<area>:<value>`.
fetch() {
  source "$(dirname "$0")/gitlab-utils.sh"
  local pr_number labels options=""
  if [ -z "${CI_COMMIT_BRANCH:-}" ]; then
    echo "No branch detected - ignoring ci labels"
  elif ! pr_number=$(find_open_pr_number "$CI_COMMIT_BRANCH" 2>&1); then
    echo "Failed to query PR: $pr_number - ignoring ci labels"
  elif [ -z "$pr_number" ]; then
    echo "No open PR found for branch $CI_COMMIT_BRANCH - ignoring ci labels"
  elif ! labels=$(gh pr view "$pr_number" --repo DataDog/dd-trace-java --json labels --jq '.labels[].name' 2>&1); then
    echo "Failed to query PR #$pr_number labels: $labels - ignoring ci labels"
  else
    options=$(printf '%s\n' "$labels" | sed -n 's/^ci:[[:space:]]*//p' | tr -d ',' | awk '{$1=$1; gsub(/ /, ":"); print}' | paste -sd, -)
    echo "PR #$pr_number ci labels: ${options:-no label}"
  fi
  echo "PR_CI_LABELS=$options" >ci_labels.env
}

# Cancels the pipeline or starts the selected manual jobs. Selected jobs stay "created" until their needs complete,
# so they are polled until they become "manual" (then played) or reach any other status (already running, skipped).
apply() {
  if jq -e 'index("skip")' <<<"$OPTIONS" >/dev/null; then
    echo "ci: skip - canceling the pipeline"
    gitlab_api POST "pipelines/$CI_PIPELINE_ID/cancel" >/dev/null
    return
  fi
  local deadline=$((SECONDS + POLL_TIMEOUT_SECONDS)) played=" " started=0 errors=0 jobs id name waiting
  # Only the first poll lists every job, to warn about labels matching none.
  jobs=$(list_jobs) || return 1
  select_jobs '
    ($options - (known_options + [.[] | select(is_test) | .name | test_jvm | select(. != null) | "jvm:" + .]))[]
    | "WARNING: '\''ci: \(gsub(":"; " "))'\'' matches no job of this pipeline"' <<<"$jobs"
  while true; do
    while IFS=$'\t' read -r id name; do
      [[ "$played" == *" $id "* ]] && continue
      played+="$id "
      if gitlab_api POST "jobs/$id/play" >/dev/null; then
        echo "Started $name"
        started=$((started + 1))
      else
        echo "ERROR: could not start $name"
        errors=$((errors + 1))
      fi
    done < <(select_jobs '.[] | select(.status == "manual" and is_selected) | "\(.id)\t\(.name)"' <<<"$jobs")
    waiting=$(select_jobs '[.[] | select(.status == "created" and is_selected) | .name] | join(", ")' <<<"$jobs")
    [ -z "$waiting" ] && break
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "ERROR: timed out waiting for jobs: $waiting"
      return 1
    fi
    echo "Waiting for jobs to be created: $waiting"
    sleep "$POLL_INTERVAL_SECONDS"
    jobs=$(list_jobs created manual) || return 1
  done
  echo "Started $started jobs"
  [ "$errors" -eq 0 ]
}

# Fails if any started amd64 job failed. Started manual jobs are the selected ones allowed to fail, as their rule
# sets allow_failure. arm64 jobs are non-blocking by design, and flaky jobs continue on failure.
verify() {
  local jobs failed
  jobs=$(list_jobs failed) || return 1
  failed=$(select_jobs '
    map(select(.stage == "tests" and is_selected and (.name | is_flaky | not) and .allow_failure and .status == "failed"))
    | sort_by(.name)[] | "ERROR: \(.name) failed: \(.web_url // "no link")"' <<<"$jobs")
  [ -z "$failed" ] && return 0
  echo "$failed"
  return 1
}

main() {
  case "${1:-}" in
    fetch)
      fetch
      return 0
      ;;
    apply | verify) ;;
    *)
      sed -n '2,/^$/s/^# \{0,1\}//p' "$0"
      return 2
      ;;
  esac
  OPTIONS=$(parse_options) || return 1
  if [ "$OPTIONS" = "[]" ]; then
    echo "No ci label"
    return 0
  fi
  echo "ci labels: $(jq -r 'sort | join(", ")' <<<"$OPTIONS")"
  if [ -z "${GITLAB_API_TOKEN:-}" ]; then
    echo "GITLAB_API_TOKEN is required to apply ci labels"
    return 1
  fi
  NEXT_PAGE_FILE=$(mktemp)
  "$1"
  local status=$?
  rm -f "$NEXT_PAGE_FILE"
  return $status
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
