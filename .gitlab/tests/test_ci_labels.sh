#!/usr/bin/env bash
# Tests .gitlab/ci_labels.sh with a fake GitLab API. Run: .gitlab/tests/test_ci_labels.sh

source "$(dirname "$0")/../ci_labels.sh"

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
NEXT_PAGE_FILE="$TMP_DIR/next_page"
CI_PIPELINE_ID=42
FAILURES=0
TESTS=0

# Prints a GitLab job as JSON.
# @param $1 the id, $2 the name, $3 the status (manual), $4 the stage (tests), $5 allow_failure (true)
job() {
  jq -cn --argjson id "$1" --arg name "$2" --arg status "${3:-manual}" --arg stage "${4:-tests}" \
    --argjson allow_failure "${5:-true}" \
    '{id: $id, name: $name, status: $status, stage: $stage, allow_failure: $allow_failure,
      web_url: "https://gitlab/jobs/\($id)"}'
}

arm64() {
  job "$1" "$2" "${3:-manual}" tests-arm64 "${4:-true}"
}

# Sets the successive job lists returned by the fake API, one JSON array per argument. The last one is repeated.
snapshots() {
  rm -f "$TMP_DIR"/snapshot.* "$TMP_DIR/requests"
  local i=0 snapshot
  for snapshot in "$@"; do
    printf '%s\n' "$snapshot" >"$TMP_DIR/snapshot.$i"
    i=$((i + 1))
  done
  echo 0 >"$TMP_DIR/poll"
  : >"$TMP_DIR/requests"
  : >"$TMP_DIR/failing_plays"
}

# Builds a JSON array from the job arguments.
jobs() {
  printf '%s\n' "$@" | jq -cs .
}

gitlab_api() {
  echo "$1 $2" >>"$TMP_DIR/requests"
  : >"$NEXT_PAGE_FILE"
  case "$2" in
    *jobs\?*)
      local poll scopes
      poll=$(cat "$TMP_DIR/poll")
      [ -f "$TMP_DIR/snapshot.$((poll + 1))" ] && echo $((poll + 1)) >"$TMP_DIR/poll"
      scopes=$(grep -o 'scope\[\]=[a-z]*' <<<"$2" | cut -d= -f2 | jq -Rcs 'split("\n") | map(select(. != ""))')
      jq -c --argjson scopes "$scopes" 'map(select(($scopes | length) == 0 or (.status | IN($scopes[]))))' \
        "$TMP_DIR/snapshot.$poll"
      ;;
    jobs/*/play)
      ! grep -qx "$(cut -d/ -f2 <<<"$2")" "$TMP_DIR/failing_plays"
      ;;
  esac
}

# Counts the sleeps in a file, as commands run in a subshell, and moves the clock instead of waiting.
sleep() {
  echo "$1" >>"$TMP_DIR/sleeps"
  SECONDS=$((SECONDS + $1))
}

# Runs a command with options, capturing its output in $OUTPUT and its exit code in $STATUS.
# @param $1 the comma-separated options, then the command
run() {
  OPTIONS=$(PR_CI_LABELS="$1" parse_options)
  shift
  : >"$TMP_DIR/sleeps"
  OUTPUT=$("$@" 2>&1; echo "status=$?")
  STATUS=${OUTPUT##*status=}
  OUTPUT=${OUTPUT%status=*}
  SLEPT=$(wc -l <"$TMP_DIR/sleeps" | tr -d ' ')
}

# Lists the ids of the played jobs.
played() {
  sed -n 's|^POST jobs/\([0-9]*\)/play$|\1|p' "$TMP_DIR/requests" | paste -sd' ' -
}

# Prints the names of the jobs selected among the job arguments.
# @param $1 the comma-separated options, then the jobs
selected() {
  OPTIONS=$(PR_CI_LABELS="$1" parse_options)
  shift
  jobs "$@" | select_jobs '[.[] | select(is_selected) | .id] | join(" ")'
}

assert_eq() {
  TESTS=$((TESTS + 1))
  if [ "$2" != "$3" ]; then
    FAILURES=$((FAILURES + 1))
    printf 'FAIL %s: expected [%s], got [%s]\n' "$1" "$2" "$3"
  fi
}

assert_contains() {
  TESTS=$((TESTS + 1))
  if [[ "$3" != *"$2"* ]]; then
    FAILURES=$((FAILURES + 1))
    printf 'FAIL %s: [%s] not found in:\n%s\n' "$1" "$2" "$3"
  fi
}

assert_eq "parse empty" "[]" "$(PR_CI_LABELS="" parse_options)"
assert_eq "parse options" '["jvm:all","jvm:zulu8","tests:flaky"]' \
  "$(PR_CI_LABELS="jvm:all, jvm:zulu8,,tests:flaky" parse_options)"
assert_eq "base name" "test_base test_flaky_inst test_smoke_semeru8_debugger" \
  "$(jq -rn "$JQ_SELECTION"' ["test_base: [zulu8, 1/4]", "test_flaky_inst 1/6", "test_smoke_semeru8_debugger"]
    | map(base_name) | join(" ")')"
assert_eq "test jvm" "zulu8 graalvm17 null" \
  "$(jq -rn "$JQ_SELECTION"' ["test_base: [zulu8, 1/4]", "test_smoke_graalvm: [graalvm17]", "agent_integration_tests"]
    | map(test_jvm) | map(tostring) | join(" ")')"

assert_eq "all jvms selects amd64 test jobs only" "1" "$(selected jvm:all \
  "$(job 1 "test_inst: [ibm8, 3/12]")" "$(job 2 agent_integration_tests)" "$(job 3 "test_flaky_inst 1/6")" \
  "$(arm64 4 "test_base_arm64: [zulu17, 1/4]")" "$(job 5 spotless manual build)")"
assert_eq "jvm label selects matching jvm only" "1" "$(selected jvm:zulu8 \
  "$(job 1 "test_base: [zulu8, 1/4]")" "$(job 2 "test_base: [zulu11, 1/4]")" "$(job 3 "test_base: [8, 1/4]")")"
assert_eq "arm64 selects default jvms" "1 2" "$(selected arch:arm64 \
  "$(arm64 1 "test_base_arm64: [17, 1/4]")" "$(arm64 2 "test_smoke_graalvm_arm64: [graalvm21]")" \
  "$(arm64 3 "test_base_arm64: [semeru17, 1/4]")" "$(arm64 4 "test_base_arm64: [11, 1/4]")" \
  "$(job 5 "test_base: [semeru17, 1/4]")")"
assert_eq "arm64 adds labeled jvms on both architectures" "1 2 3" "$(selected arch:arm64,jvm:zulu11 \
  "$(arm64 1 "test_base_arm64: [zulu11, 1/4]")" "$(job 2 "test_base: [zulu11, 1/4]")" \
  "$(arm64 3 "test_base_arm64: [21, 1/4]")")"
assert_eq "arm64 all jvms excludes java 11" "1" "$(selected arch:arm64,jvm:all \
  "$(arm64 1 "test_base_arm64: [semeru17, 1/4]")" "$(arm64 2 "test_base_arm64: [zulu11, 1/4]")")"
assert_eq "arm64 all jvms with jvm 11" "2" "$(selected arch:arm64,jvm:all,jvm:11 \
  "$(arm64 2 "test_base_arm64: [zulu11, 1/4]")")"
assert_eq "flaky label" "1 2" "$(selected tests:flaky \
  "$(job 1 "test_flaky: [:smokeTest, 1/4]")" "$(job 2 "test_flaky_inst 2/6")" "$(job 3 "test_base: [zulu8, 1/4]")")"

snapshots "$(jobs "$(job 1 "test_base: [zulu8, 1/4]")")"
run skip,jvm:all apply
assert_eq "skip succeeds" 0 "$STATUS"
assert_eq "skip cancels the pipeline" "POST pipelines/$CI_PIPELINE_ID/cancel" "$(cat "$TMP_DIR/requests")"

snapshots \
  "$(jobs "$(job 1 "test_base: [zulu8, 1/4]" created)" "$(job 2 "test_base: [8, 1/4]" created)")" \
  "$(jobs "$(job 1 "test_base: [zulu8, 1/4]")" "$(job 2 "test_base: [8, 1/4]" pending)")" \
  "$(jobs "$(job 1 "test_base: [zulu8, 1/4]" pending)" "$(job 2 "test_base: [8, 1/4]" running)")"
run jvm:all apply
assert_eq "plays selected manual jobs once created" "0 1 1" "$STATUS $(played) $SLEPT"
assert_contains "polls only created and manual jobs" "scope[]=created&scope[]=manual" "$(cat "$TMP_DIR/requests")"

snapshots "$(jobs "$(job 1 "test_base: [8, 1/4]" running)" "$(job 2 "test_base: [zulu8, 1/4]" skipped)")"
run jvm:all apply
assert_eq "ignores jobs already running or skipped" "0  0" "$STATUS $(played) $SLEPT"

snapshots "$(jobs "$(job 1 "test_base: [zulu8, 1/4]")" "$(job 2 "test_base: [zulu8, 2/4]")")"
echo 1 >"$TMP_DIR/failing_plays"
run jvm:zulu8 apply
assert_eq "play failure fails after starting the other jobs" "1 1 2" "$STATUS $(played)"
assert_contains "play failure is reported" "ERROR: could not start test_base: [zulu8, 1/4]" "$OUTPUT"

snapshots "$(jobs "$(job 1 "test_base: [zulu8, 1/4]" created)")"
run jvm:zulu8 apply
assert_eq "times out waiting for created jobs" "1 $((POLL_TIMEOUT_SECONDS / POLL_INTERVAL_SECONDS))" "$STATUS $SLEPT"

snapshots "$(jobs "$(job 1 "test_base: [zulu8, 1/4]" running)")"
run jvm:ubuntu17,jvm:zulu8 apply
assert_contains "warns about unknown labels" "WARNING: 'ci: jvm ubuntu17' matches no job" "$OUTPUT"
run tests:rerun,cache:skip,logs:debug apply
assert_eq "script options are known" "0  " "$STATUS $(played) $(grep -c WARNING <<<"$OUTPUT" | grep -v '^0$')"

snapshots "$(jobs \
  "$(job 1 "test_base: [zulu8, 1/4]" failed)" \
  "$(job 2 "test_base: [8, 1/4]" failed tests false)" \
  "$(job 3 "test_base: [zulu8, 2/4]" success)" \
  "$(job 4 "test_flaky_inst 1/6" failed)" \
  "$(job 5 "test_base: [ibm8, 1/4]")" \
  "$(arm64 6 "test_base_arm64: [zulu8, 1/4]" failed)")"
run jvm:zulu8,tests:flaky,arch:arm64 verify
assert_eq "verify fails on started job failure" 1 "$STATUS"
assert_eq "verify links the failed jobs only" "ERROR: test_base: [zulu8, 1/4] failed: https://gitlab/jobs/1" \
  "$(printf '%s' "$OUTPUT" | sed '/^$/d')"
run tests:flaky verify
assert_eq "verify ignores flaky and unselected jobs" 0 "$STATUS"

SCRIPT="$(dirname "$0")/../ci_labels.sh"
assert_eq "no label needs no token" "0 0" \
  "$(PR_CI_LABELS="" "$SCRIPT" apply >/dev/null; echo -n "$? "; env -u PR_CI_LABELS "$SCRIPT" verify >/dev/null; echo $?)"
assert_eq "label requires a token" 1 \
  "$(PR_CI_LABELS=jvm:all GITLAB_API_TOKEN="" "$SCRIPT" apply >/dev/null; echo $?)"
assert_eq "usage" 2 "$("$SCRIPT" >/dev/null; echo $?)"

echo "Ran $TESTS tests, $FAILURES failures"
[ "$FAILURES" -eq 0 ]
