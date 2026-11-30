#!/usr/bin/env bash
#
# One command for the Kafka macro benchmark, in containers: measures the tracer's cost per Kafka
# record for each variant against a NoAgent baseline, on Docker (laptops) or Podman (Bits workers),
# with no broker or Kafka install to manage.
#
#   ./run.sh                          # NoAgent vs this checkout
#   ./run.sh current 1.69.1           # ... and a release
#   ./run.sh base=path/to/a.jar head=path/to/b.jar
#   WORKLOAD=enricher ./run.sh current
#
# Each variant is `current` (builds this checkout's shadow jar), a release version (downloaded from
# GitHub releases, else Maven Central), or a jar path; prefix any of them with `label=` to name it.
# NoAgent is always run.
#
# The workload is Speedlab's java/kafka-records leaf (DataDog/speedlab images/java/kafka-records),
# fetched at SPEEDLAB_REF and run with its run-direct.sh: every run starts a fresh broker, fills it
# with traced records without an agent (identical in every run), and consumes them under the
# variant's agent against an agent stub that serves a real Agent's /info. Speedlab runs the same
# workload on dedicated hosts for the release history; this is the quick same-machine A/B.
#
# Knobs (passed to run-direct.sh): WORKLOAD (consumer|enricher), MESSAGES (3000000), REPS (3),
# JAVA_HEAP (256m), HEADER_PROFILE (rule-0.1|keep-all), COPY_HEADERS, APP_CPUS, CONTAINER_ENGINE.
# Workload source: SPEEDLAB_REF, SPEEDLAB_REPO, or SPEEDLAB_LEAF_DIR for a local leaf directory.
#
# Requires: docker or podman, git, curl, unzip, and a JDK for `current`.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../../.." && pwd)"
build_dir="$script_dir/build"
log() { echo "[kafka] $*" >&2; }

# The Speedlab revision whose images/java/kafka-records this runs. Bump it deliberately: a changed
# workload makes earlier numbers incomparable. This is the head of DataDog/speedlab#165, which adds
# the leaf; re-pin to its merge commit once it lands.
speedlab_ref="${SPEEDLAB_REF:-42175b446c1774b29de874074d3ef09cdc5069c2}"
speedlab_repo="${SPEEDLAB_REPO:-https://github.com/DataDog/speedlab.git}"
leaf_path=images/java/kafka-records

fetch_leaf() {
  if [ -n "${SPEEDLAB_LEAF_DIR:-}" ]; then
    [ -x "$SPEEDLAB_LEAF_DIR/run-direct.sh" ] \
      || { log "ERROR: SPEEDLAB_LEAF_DIR has no run-direct.sh: $SPEEDLAB_LEAF_DIR"; exit 1; }
    (cd "$SPEEDLAB_LEAF_DIR" && pwd)
    return
  fi
  if [ -z "$speedlab_ref" ]; then
    log "ERROR: no Speedlab revision is pinned yet; set SPEEDLAB_LEAF_DIR to a kafka-records leaf"
    log "  (e.g. a DataDog/speedlab checkout's $leaf_path), or SPEEDLAB_REF to a revision that has it"
    exit 1
  fi
  local checkout="$build_dir/speedlab-$speedlab_ref"
  if [ ! -x "$checkout/$leaf_path/run-direct.sh" ]; then
    log "fetching $leaf_path from $speedlab_repo at $speedlab_ref"
    rm -rf "$checkout"
    mkdir -p "$checkout"
    # Only the leaf: a shallow, blobless fetch of the one revision, sparse-checked-out.
    git -C "$checkout" init -q
    git -C "$checkout" remote add origin "$speedlab_repo"
    git -C "$checkout" sparse-checkout set "$leaf_path" >&2
    git -C "$checkout" fetch -q --depth 1 --filter=blob:none origin "$speedlab_ref" \
      || { log "ERROR: could not fetch $speedlab_ref from $speedlab_repo (needs read access to DataDog/speedlab)"; exit 1; }
    git -C "$checkout" checkout -q FETCH_HEAD
    [ -x "$checkout/$leaf_path/run-direct.sh" ] \
      || { log "ERROR: $speedlab_ref has no $leaf_path/run-direct.sh"; exit 1; }
  fi
  echo "$checkout/$leaf_path"
}

# Resolves a variant token to an agent jar path (on stdout; everything else goes to stderr).
resolve_jar() {
  local v="$1"
  if [ -f "$v" ]; then
    unzip -p "$v" dd-java-agent.version >/dev/null 2>&1 \
      || { log "ERROR: $v is not a dd-java-agent jar (no dd-java-agent.version)"; exit 1; }
    echo "$(cd "$(dirname "$v")" && pwd)/$(basename "$v")"; return
  fi
  if [ "$v" = "current" ]; then
    log "building this checkout's shadow jar (:dd-java-agent:shadowJar)"
    (cd "$repo_root" && ./gradlew -q :dd-java-agent:shadowJar >&2) \
      || { log "ERROR: shadow jar build failed"; exit 1; }
    local jar
    jar=$(ls -t "$repo_root"/dd-java-agent/build/libs/dd-java-agent-*.jar 2>/dev/null \
      | grep -v -e '-sources' -e '-javadoc' | head -1 || true)
    [ -n "$jar" ] || { log "ERROR: shadow jar not found after the build"; exit 1; }
    echo "$jar"; return
  fi
  if [[ ! "$v" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    log "ERROR: '$v' is not a jar, 'current' or a release version"
    exit 1
  fi
  local dest="$build_dir/agents/dd-java-agent-$v.jar"
  if [ ! -f "$dest" ]; then
    mkdir -p "$build_dir/agents"
    local gh="https://github.com/DataDog/dd-trace-java/releases/download/v$v/dd-java-agent-$v.jar"
    local mvn="https://repo1.maven.org/maven2/com/datadoghq/dd-java-agent/$v/dd-java-agent-$v.jar"
    log "downloading dd-java-agent $v"
    curl -fsSL "$gh" -o "$dest" 2>/dev/null || curl -fsSL "$mvn" -o "$dest" \
      || { rm -f "$dest"; log "ERROR: could not download $v ($gh, $mvn)"; exit 1; }
  fi
  echo "$dest"
}

# First, so a missing workload fails before a shadow jar build.
leaf=$(fetch_leaf) || exit 1

tokens=("$@")
[ ${#tokens[@]} -gt 0 ] || tokens=(current)

specs=(NoAgent)
seen=" noagent "
for token in "${tokens[@]}"; do
  [ "$token" = NoAgent ] && continue
  if [[ "$token" == *=* ]]; then
    label="${token%%=*}" source="${token#*=}"
  else
    label="$(basename "$token" .jar)" source="$token"
  fi
  label="${label//[!a-zA-Z0-9._-]/_}"
  [[ "$seen" != *" $label "* ]] || { log "ERROR: two variants are labeled '$label'; name them with label=..."; exit 1; }
  seen="$seen$label "
  # resolve_jar runs in a command substitution, where its `exit 1` only leaves the subshell.
  jar=$(resolve_jar "$source") || exit 1
  specs+=("$label=$jar")
done

export RESULTS_DIR="${RESULTS_DIR:-$build_dir/results/containerized-$(date +%Y%m%d-%H%M%S)}"
log "workload: $leaf"
log "variants: ${specs[*]}"
exec "$leaf/run-direct.sh" "${specs[@]}"
