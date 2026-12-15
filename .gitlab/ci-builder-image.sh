#!/usr/bin/env bash
# Run from the repository root. build shallow-clones and pushes per-arch images
# on a cache miss; publish assembles, signs, and tags multi-arch manifests and
# exports image.env for downstream Gradle jobs.
set -euo pipefail
shopt -s inherit_errexit

readonly source_url=https://github.com/DataDog/dd-trace-java-docker-build.git
readonly local_image=ghcr.io/datadog/dd-trace-java-docker-build
readonly repository=registry.ddbuild.io/ci/dd-trace-java
readonly variants=(base latest 7 8 11 17 21 25 28 tip ibm8 oracle8 zulu8 zulu11
  semeru8 semeru11 semeru17 graalvm17 graalvm21 graalvm25)
readonly work=.ci-builder
readonly source_dir=$work/source
readonly image_env=$work/image.env
readonly digest_pattern='^sha256:[0-9a-f]{64}$'

declare -A verified=()

fail() {
  printf '%s\n' "$*" >&2
  exit 1
}

amd64_only() {
  [[ $1 == 7 || $1 == ibm8 ]]
}

# Hash CI_BUILDER_SOURCE_SHA as the cache key input. Include any future local
# Dockerfile patches or base-image overlays here so tags stay content-addressed.
builder_key() {
  local revision=${CI_BUILDER_SOURCE_SHA:-}
  [[ $revision =~ ^[0-9a-f]{40}$ ]] || fail "CI_BUILDER_SOURCE_SHA must be a full Git commit SHA"
  printf '%s\n' "$revision" | sha256sum | cut -d' ' -f1
}

# Empty output means the image is missing; any other registry error aborts.
registry_digest() {
  local result
  if result=$(crane digest "$1" 2>&1); then
    [[ $result =~ $digest_pattern ]] || fail "Invalid manifest digest for $1: $result"
    printf '%s\n' "$result"
  elif [[ $result != *MANIFEST_UNKNOWN* && $result != *NAME_UNKNOWN* ]]; then
    fail "Registry lookup failed for $1: $result"
  fi
}

require_digest() {
  local digest
  digest=$(registry_digest "$1")
  [[ -n $digest ]] || fail "Missing image: $1"
  printf '%s\n' "$digest"
}

ensure_signed() {
  local digest=$1 sign=${2:-false}
  [[ -z ${verified[$digest]:-} ]] || return 0
  if [[ $sign == true ]]; then
    ddsign sign "$repository@$digest"
  fi
  ddsign verify "$repository@$digest"
  verified[$digest]=1
}

checkout_source() {
  rm -rf "$source_dir"
  mkdir -p "$source_dir"
  git -C "$source_dir" init --quiet
  git -C "$source_dir" fetch --quiet --depth=1 "$source_url" "$CI_BUILDER_SOURCE_SHA"
  git -C "$source_dir" checkout --quiet --detach "$CI_BUILDER_SOURCE_SHA"
}

build() {
  local arch=${1:-} key variant image digest
  local -a missing=()
  [[ $arch == amd64 || $arch == arm64 ]] || fail "Unsupported architecture: $arch"
  key=$(builder_key)

  # Reuse published manifests or per-arch tags from earlier attempts.
  for variant in "${variants[@]}"; do
    if [[ $arch == arm64 ]] && amd64_only "$variant"; then continue; fi
    image=$repository:$key-$variant
    digest=$(registry_digest "$image")
    [[ -n $digest ]] || digest=$(registry_digest "$image-$arch")
    [[ -n $digest ]] || missing+=("$variant")
  done
  if (( ${#missing[@]} == 0 )); then
    echo "Reusing existing $arch images for $key"
    return
  fi
  [[ -n ${ORACLE_JAVA8_TOKEN:-} ]] || fail "Set the protected ORACLE_JAVA8_TOKEN for cold builds"

  checkout_source
  (
    cd "$source_dir"
    unset GITHUB_OUTPUT
    export GITHUB_REF_NAME=master PLATFORM=linux/$arch
    ./build
    ./build --test
  )
  for variant in "${missing[@]}"; do
    image=$repository:$key-$variant-$arch
    docker tag "$local_image:$variant" "$image"
    docker push "$image"
  done
}

publish() {
  local key variant tag staging digest arch
  local -a sources=()
  key=$(builder_key)
  mkdir -p "$work"

  for variant in "${variants[@]}"; do
    tag=$key-$variant
    digest=$(registry_digest "$repository:$tag")
    if [[ -z $digest ]]; then
      sources=()
      for arch in amd64 arm64; do
        if [[ $arch == arm64 ]] && amd64_only "$variant"; then continue; fi
        sources+=("$repository@$(require_digest "$repository:$tag-$arch")")
      done
      # Sign the staging manifest by digest before exposing it under the final tag.
      staging=$repository:$tag-staging
      docker buildx imagetools create --prefer-index=false --tag "$staging" "${sources[@]}"
      digest=$(require_digest "$staging")
      ensure_signed "$digest" true
      crane tag "$repository@$digest" "$tag"
    else
      ensure_signed "$digest"
    fi
  done

  cat > "$image_env" <<EOF
JAVA_CI_BUILDER_REPO=$repository
JAVA_CI_BUILDER_PREFIX=$key-
ORG_GRADLE_PROJECT_ciBuilderImage=$repository:$key-
EOF
}

case ${1:-} in
  build) build "${2:-}" ;;
  publish) publish ;;
  *) fail "Usage: $0 {build <amd64|arm64>|publish}" ;;
esac
