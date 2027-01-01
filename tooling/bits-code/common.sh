#!/usr/bin/env bash

FFE_SUBMODULE="dd-openfeature/src/test/fixtures/ffe-system-test-data"

log() {
  printf '\n==> %s\n' "$*"
}

warn() {
  printf 'WARNING: %s\n' "$*" >&2
}

submodule_is_registered() {
  local submodule_path="${1:-${FFE_SUBMODULE}}"
  [ -f .gitmodules ] && [[ "$(git ls-files --stage -- "${submodule_path}")" == "160000 "* ]]
}

submodule_is_initialized() {
  local submodule_path="${1:-${FFE_SUBMODULE}}"
  [ -d "${submodule_path}/.git" ] || [ -f "${submodule_path}/.git" ]
}

unshallow_submodule_if_needed() {
  local submodule_path="${1:-${FFE_SUBMODULE}}"
  if submodule_is_initialized "${submodule_path}" &&
    [ "$(git -C "${submodule_path}" rev-parse --is-shallow-repository 2>/dev/null || true)" = "true" ]; then
    git -C "${submodule_path}" fetch --unshallow || warn "Unable to unshallow ${submodule_path}"
  fi
}

reset_dirty_submodule_if_mismatched() {
  local submodule_path="${1:-${FFE_SUBMODULE}}"
  local submodule_status="$2"
  if [[ "${submodule_status}" == +* ]] &&
    submodule_is_initialized "${submodule_path}" &&
    git -C "${submodule_path}" rev-parse --verify HEAD >/dev/null 2>&1 &&
    [ -n "$(git -C "${submodule_path}" status --porcelain --untracked-files=no)" ]; then
    log "Restoring clean working tree for ${submodule_path}"
    git -C "${submodule_path}" reset --hard HEAD || warn "Unable to reset ${submodule_path} working tree"
  fi
}

sync_and_update_submodule() {
  local submodule_path="${1:-${FFE_SUBMODULE}}"
  local failure_message="$2"
  local submodule_status="${3-}"

  if [ -z "${submodule_status}" ]; then
    submodule_status="$(git submodule status -- "${submodule_path}" 2>/dev/null || true)"
  fi
  if ! git submodule sync -- "${submodule_path}"; then
    warn "${failure_message}"
    return 1
  fi
  unshallow_submodule_if_needed "${submodule_path}"
  reset_dirty_submodule_if_mismatched "${submodule_path}" "${submodule_status}"
  if ! git submodule update --init -- "${submodule_path}"; then
    warn "${failure_message}"
    return 1
  fi
  unshallow_submodule_if_needed "${submodule_path}"
}

run_gradle_with_retries() {
  local label="$1"
  shift
  local attempt=1
  local max_attempts=2
  local retry_delay=10

  while [ "$attempt" -le "$max_attempts" ]; do
    log "Running ${label} (attempt $attempt/$max_attempts)"
    if ./gradlew --no-daemon --no-parallel --max-workers=2 "$@"; then
      return 0
    fi

    if [ "$attempt" -eq "$max_attempts" ]; then
      warn "${label} failed after $max_attempts attempts"
      return 1
    fi

    warn "Gradle failed, likely during dependency resolution; retrying in ${retry_delay}s"
    sleep "$retry_delay"
    attempt=$((attempt + 1))
    retry_delay=$((retry_delay * 2))
    if [ "$retry_delay" -gt 120 ]; then
      retry_delay=120
    fi
  done
}
