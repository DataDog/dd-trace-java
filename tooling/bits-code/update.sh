#!/usr/bin/env bash
set -euo pipefail

log() {
  printf '\n==> %s\n' "$*"
}

warn() {
  printf 'WARNING: %s\n' "$*" >&2
}

gradle_user_home="${GRADLE_USER_HOME:-${HOME}/.gradle}"
snapshot_marker="${gradle_user_home}/.dd-trace-java-bits-snapshot-sha"
proxy_init_source="build-logic/smoke-test-app/src/main/resources/datadog/buildlogic/smoketest/proxy-repositories.init.gradle.kts"
proxy_init_target="${gradle_user_home}/init.d/dd-trace-java-proxy-repositories.init.gradle.kts"
snapshot_sha=""
refresh_submodules=false
refresh_gradle=false

if [ -r "${snapshot_marker}" ]; then
  snapshot_sha="$(tr -d '[:space:]' <"${snapshot_marker}")"
fi

if [ -n "${snapshot_sha}" ] && git cat-file -e "${snapshot_sha}^{commit}" 2>/dev/null; then
  if ! git diff --quiet "${snapshot_sha}" HEAD -- \
    .gitmodules \
    dd-java-agent/agent-jmxfetch/integrations-core \
    dd-openfeature/src/test/fixtures/ffe-system-test-data; then
    refresh_submodules=true
  fi

  if ! git diff --quiet "${snapshot_sha}" HEAD -- \
    build.gradle \
    build.gradle.kts \
    settings.gradle \
    settings.gradle.kts \
    gradle.properties \
    gradle/ \
    buildSrc/ \
    build-logic/; then
    refresh_gradle=true
  fi
else
  warn "Snapshot revision marker is unavailable; comparing the branch with origin/master"
  if git cat-file -e "origin/master^{commit}" 2>/dev/null; then
    snapshot_sha="origin/master"

    if ! git diff --quiet "${snapshot_sha}" HEAD -- \
      .gitmodules \
      dd-java-agent/agent-jmxfetch/integrations-core \
      dd-openfeature/src/test/fixtures/ffe-system-test-data; then
      refresh_submodules=true
    fi

    if ! git diff --quiet "${snapshot_sha}" HEAD -- \
      build.gradle \
      build.gradle.kts \
      settings.gradle \
      settings.gradle.kts \
      gradle.properties \
      gradle/ \
      buildSrc/ \
      build-logic/; then
      refresh_gradle=true
    fi
  else
    warn "origin/master is unavailable; deferring cache refresh to the requested build"
  fi
fi

if [ -f "${proxy_init_source}" ]; then
  mkdir -p "$(dirname "${proxy_init_target}")"
  if ! cmp -s "${proxy_init_source}" "${proxy_init_target}"; then
    log "Refreshing Gradle repository proxy configuration"
    install -m 0644 "${proxy_init_source}" "${proxy_init_target}"
    refresh_gradle=true
  fi
fi

if [ "${refresh_submodules}" = false ]; then
  if ! submodule_status="$(git submodule status --recursive)" ||
    grep -q '^[-+U]' <<<"${submodule_status}"; then
    refresh_submodules=true
  fi
fi

if [ "${refresh_submodules}" = true ]; then
  log "Refreshing repository submodules"
  git submodule sync --recursive
  git submodule update --init --recursive --depth 1 || {
    warn "Unable to update one or more optional submodules in this sandbox"
  }
else
  log "Submodule checkouts match the gitlinks; skipping update"
fi

if [ "${refresh_gradle}" = true ]; then
  log "Gradle configuration changed; refreshing the configuration cache"
  ./gradlew --no-daemon --no-parallel --max-workers=2 help || {
    warn "Gradle configuration warm-up could not complete in this sandbox"
  }
else
  log "Gradle configuration inputs are unchanged; preserving the snapshot cache"
fi

git rev-parse HEAD >"${snapshot_marker}"
