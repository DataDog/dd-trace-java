#!/usr/bin/env bash
set -euo pipefail

log() {
  printf '\n==> %s\n' "$*"
}

warn() {
  printf 'WARNING: %s\n' "$*" >&2
}

have() {
  command -v "$1" >/dev/null 2>&1
}

java_major_version() {
  java -version 2>&1 | awk -F '"' '/version/ { split($2, parts, "."); if (parts[1] == "1") print parts[2]; else print parts[1]; exit }'
}

apt_install() {
  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "$@"
}

apt_has_candidate() {
  apt-cache policy "$1" | awk '
    $1 == "Candidate:" && $2 != "" && $2 != "(none)" { found = 1 }
    END { exit !found }
  '
}

apt_update() {
  if ! apt-get update; then
    warn "apt-get update reported repository errors; continuing with any cached package indexes"
  fi
}

all_commands_available() {
  local cmd
  for cmd in "$@"; do
    have "$cmd" || return 1
  done
}

ensure_base_packages() {
  local packages=(ca-certificates curl git unzip zip procps gcc g++ make)
  if all_commands_available curl git unzip zip awk gcc g++ make; then
    log "Base build packages are already available"
    return
  fi

  log "Installing base build packages"
  apt_update
  apt_install "${packages[@]}"
  apt-get clean
  rm -rf /var/lib/apt/lists/*
}

select_jenv_java21() {
  if have jenv && jenv versions --bare 2>/dev/null | awk '$1 ~ /^(21|21\.0|21\.)$/ { found=1 } END { exit !found }'; then
    log "Selecting JDK 21 with jenv"
    jenv global 21
    jenv rehash
    return 0
  fi
  return 1
}

ensure_jdk() {
  if have java; then
    local major
    major="$(java_major_version || true)"
    if [ -n "$major" ] && [ "$major" -ge 21 ]; then
      log "JDK $major is already available on PATH"
      return
    fi
    warn "Found Java ${major:-unknown}; JDK 21 or newer is required"
  fi

  if select_jenv_java21 && [ "$(java_major_version || true)" -ge 21 ]; then
    return
  fi

  log "Installing OpenJDK 21"
  apt_update
  apt_install openjdk-21-jdk
  if select_jenv_java21; then
    :
  fi
  apt-get clean
  rm -rf /var/lib/apt/lists/*
}

ensure_docker_cli() {
  if have docker; then
    log "Docker command is already available"
    return
  fi

  log "Installing Docker command line tools"
  apt_update
  if apt_has_candidate docker.io; then
    apt_install docker.io
  else
    warn "docker.io is not available from configured apt repositories; Docker-backed tests require a Docker-compatible runtime"
  fi
  if apt_has_candidate docker-compose-v2; then
    apt_install docker-compose-v2
  elif apt_has_candidate docker-compose-plugin; then
    apt_install docker-compose-plugin
  else
    warn "Docker Compose v2 package is not available from configured apt repositories"
  fi
  apt-get clean
  rm -rf /var/lib/apt/lists/*
}

configure_gradle_dependency_proxies() {
  local proxy_init_source="build-logic/smoke-test-app/src/main/resources/datadog/buildlogic/smoketest/proxy-repositories.init.gradle.kts"
  local gradle_user_home="${GRADLE_USER_HOME:-${HOME}/.gradle}"

  : "${MAVEN_REPOSITORY_PROXY:?MAVEN_REPOSITORY_PROXY must be configured}"
  : "${GRADLE_PLUGIN_PROXY:?GRADLE_PLUGIN_PROXY must be configured}"

  export ORG_GRADLE_PROJECT_mavenRepositoryProxy="${MAVEN_REPOSITORY_PROXY}"
  export ORG_GRADLE_PROJECT_gradlePluginProxy="${GRADLE_PLUGIN_PROXY}"
  export GRADLE_USER_HOME="${gradle_user_home}"

  if [ ! -f "${proxy_init_source}" ]; then
    warn "Gradle proxy init script is missing: ${proxy_init_source}"
    return 1
  fi

  log "Installing repository-wide Gradle proxy configuration"
  mkdir -p "${GRADLE_USER_HOME}/init.d"
  install -m 0644 "${proxy_init_source}" "${GRADLE_USER_HOME}/init.d/dd-trace-java-proxy-repositories.init.gradle.kts"
}

configure_gradle_jvm_proxy() {
  local proxy_url="${HTTPS_PROXY:-${https_proxy:-}}"
  local proxy_authority
  local proxy_host_port
  local proxy_host
  local proxy_port

  if [ -z "${proxy_url}" ]; then
    warn "HTTPS_PROXY is not configured; Gradle may not reach private repository endpoints"
    return
  fi

  proxy_authority="${proxy_url#*://}"
  proxy_authority="${proxy_authority%%/*}"
  proxy_host_port="${proxy_authority##*@}"
  proxy_host="${proxy_host_port%:*}"
  proxy_port="${proxy_host_port##*:}"
  if [ "${proxy_host}" = "${proxy_port}" ]; then
    proxy_port=80
  fi

  log "Configuring Gradle to use the Bits runner HTTP proxy"
  {
    printf '\nsystemProp.http.proxyHost=%s\n' "${proxy_host}"
    printf 'systemProp.http.proxyPort=%s\n' "${proxy_port}"
    printf 'systemProp.https.proxyHost=%s\n' "${proxy_host}"
    printf 'systemProp.https.proxyPort=%s\n' "${proxy_port}"
    printf 'systemProp.http.nonProxyHosts=localhost|127.*\n'
  } >>"${GRADLE_USER_HOME}/gradle.properties"
}

initialize_optional_submodules() {
  if [ ! -f .gitmodules ]; then
    return
  fi

  log "Initializing optional repository submodules for the snapshot"
  git submodule sync --recursive
  git submodule update --init --recursive --depth 1 || {
    warn "Unable to initialize one or more optional submodules in this sandbox"
  }
}

record_snapshot_revision() {
  local marker="${GRADLE_USER_HOME}/.dd-trace-java-bits-snapshot-sha"
  git rev-parse HEAD >"${marker}"
  log "Recorded snapshot revision $(cat "${marker}")"
}

run_focused_test_with_retries() {
  local attempt=1
  local max_attempts=2
  local retry_delay=10

  while [ "$attempt" -le "$max_attempts" ]; do
    log "Running DDSpanIdTest (attempt $attempt/$max_attempts)"
    if ./gradlew --no-daemon --no-parallel --max-workers=2 \
      :dd-trace-api:test \
      --tests "datadog.trace.api.DDSpanIdTest"; then
      return 0
    fi

    if [ "$attempt" -eq "$max_attempts" ]; then
      warn "Focused Gradle test failed after $max_attempts attempts"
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

main() {
  ensure_base_packages
  ensure_jdk
  ensure_docker_cli
  initialize_optional_submodules
  configure_gradle_dependency_proxies
  configure_gradle_jvm_proxy
  run_focused_test_with_retries
  record_snapshot_revision
  log "Repository setup and focused test complete"
}

main "$@"
