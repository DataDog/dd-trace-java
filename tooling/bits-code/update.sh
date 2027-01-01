#!/usr/bin/env bash
set -euo pipefail

script_dir="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
source "${script_dir}/common.sh"

gradle_user_home="${GRADLE_USER_HOME:-${HOME}/.gradle}"
snapshot_marker="${gradle_user_home}/.dd-trace-java-bits-snapshot-sha"
proxy_init_source="build-logic/smoke-test-app/src/main/resources/datadog/buildlogic/smoketest/proxy-repositories.init.gradle.kts"
proxy_init_target="${gradle_user_home}/init.d/dd-trace-java-proxy-repositories.init.gradle.kts"
submodule_status=""
snapshot_sha=""
refresh_submodules=false
refresh_gradle=false

if [ -r "${snapshot_marker}" ]; then
  snapshot_sha="$(tr -d '[:space:]' <"${snapshot_marker}")"
fi

if [ -z "${snapshot_sha}" ] || ! git cat-file -e "${snapshot_sha}^{commit}" 2>/dev/null; then
  warn "Snapshot revision marker is unavailable; comparing the branch with origin/master"
  if git cat-file -e "origin/master^{commit}" 2>/dev/null; then
    snapshot_sha="origin/master"
  else
    warn "origin/master is unavailable; deferring cache refresh to the requested build"
    snapshot_sha=""
  fi
fi

if [ -n "${snapshot_sha}" ]; then
  if ! git diff --quiet "${snapshot_sha}" HEAD -- \
    .gitmodules \
    "${FFE_SUBMODULE}"; then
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
fi

if [ -f "${proxy_init_source}" ]; then
  mkdir -p "$(dirname "${proxy_init_target}")"
  if ! cmp -s "${proxy_init_source}" "${proxy_init_target}"; then
    log "Refreshing Gradle repository proxy configuration"
    install -m 0644 "${proxy_init_source}" "${proxy_init_target}"
    refresh_gradle=true
  fi
fi

if submodule_is_registered "${FFE_SUBMODULE}"; then
  if [ "${refresh_submodules}" = false ]; then
    if ! submodule_status="$(git submodule status -- "${FFE_SUBMODULE}")" ||
      [[ "${submodule_status}" == [-+U]* ]]; then
      refresh_submodules=true
    fi
  fi

  if [ "${refresh_submodules}" = true ]; then
    log "Refreshing ${FFE_SUBMODULE} submodule"
    sync_and_update_submodule "${FFE_SUBMODULE}" "Unable to update ${FFE_SUBMODULE} in this sandbox" "${submodule_status}" || true
  else
    log "Submodule checkout matches the gitlink; skipping update"
    unshallow_submodule_if_needed "${FFE_SUBMODULE}"
  fi
fi

if [ "${refresh_gradle}" = true ]; then
  log "Gradle configuration changed; refreshing the configuration cache"
  if ! run_gradle_with_retries "Gradle configuration warm-up" help; then
    warn "Gradle configuration warm-up could not complete in this sandbox"
  fi
else
  log "Gradle configuration inputs are unchanged; preserving the snapshot cache"
fi

git rev-parse HEAD >"${snapshot_marker}"
