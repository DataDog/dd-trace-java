#!/usr/bin/env bash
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

registry_digest() {
  local image=$1 result
  if result=$(crane digest "$image" 2>&1); then
    [[ $result =~ $digest_pattern ]] || fail "Invalid manifest digest for $image: $result"
    printf '%s\n' "$result"
  elif [[ $result != *MANIFEST_UNKNOWN* && $result != *NAME_UNKNOWN* ]]; then
    fail "Registry lookup failed for $image: $result"
  fi
}

pin_images() (
  shopt -s nocasematch
  local stage line newline prefix ref resolved digest latest offset
  local latest_arg='${LATEST_VERSION}'
  local stage_pattern='^FROM +.* +AS +([a-z0-9_-]+)[[:space:]]*$'
  local ref_pattern='^(FROM +(--platform=[^[:space:]]+ +)?|COPY +--from=|# syntax=)([^[:space:]]+)'
  local -A stages=([scratch]=1) pinned=()
  latest=$(sed -n 's/^readonly LATEST_VERSION="\([0-9][0-9]*\)".*/\1/p' "$source_dir/build")
  [[ $latest =~ ^[0-9]+$ ]] || fail "The builder script must declare LATEST_VERSION"

  while IFS= read -r line || [[ -n $line ]]; do
    if [[ $line =~ $stage_pattern ]]; then
      stage=${BASH_REMATCH[1],,}
      stages[$stage]=1
    fi
  done < "$source_dir/Dockerfile"

  while :; do
    newline=$'\n'
    if ! IFS= read -r line; then
      [[ -n $line ]] || break
      newline=
    fi
    if [[ $line =~ $ref_pattern ]]; then
      prefix=${BASH_REMATCH[1]}
      ref=${BASH_REMATCH[3]}
      stage=${ref,,}
      if [[ -z ${stages[$stage]:-} && $ref != '${ALL_JDK_STAGE}' && $ref != '${FULL_STAGE}' ]]; then
        resolved=${ref//"$latest_arg"/$latest}
        [[ $resolved != *'$'* ]] || fail "Unresolved Dockerfile image reference: $ref"
        if [[ -z ${pinned[$resolved]:-} ]]; then
          if [[ $resolved == *@* ]]; then
            pinned[$resolved]=$resolved
          else
            digest=$(crane digest "$resolved")
            [[ $digest =~ $digest_pattern ]] || fail "Invalid manifest digest for $resolved: $digest"
            pinned[$resolved]=$resolved@$digest
          fi
        fi
        offset=$((${#prefix} + ${#ref}))
        line="$prefix${pinned[$resolved]}${line:offset}"
      fi
    fi
    printf '%s%s' "$line" "$newline"
  done < "$source_dir/Dockerfile" > "$work/Dockerfile.locked"

  mv "$work/Dockerfile.locked" "$source_dir/Dockerfile"
  printf '%s\n' "${pinned[@]}" | LC_ALL=C sort -u > "$work/upstream"
)

builder_key() {
  local file sum
  # Keep the byte format used by the original resolver so existing tags stay usable.
  sum=$(
    for file in .dockerignore Dockerfile build; do
      printf '%s\0' "$file"
      openssl dgst -sha256 -binary "$source_dir/$file"
    done | sha256sum
  )
  printf '%s\n' "${sum%% *}"
}

check_cooldown() {
  local ref created created_epoch now
  now=$(date +%s)
  while IFS= read -r ref; do
    # The Dockerfile frontend is a BuildKit executable, outside the base-image check.
    [[ $ref == docker/dockerfile:* ]] && continue
    created=$(crane config --platform=linux/amd64 "$ref" | jq -er '.created')
    created_epoch=$(date -u -d "$created" +%s)
    (( now - created_epoch >= 48 * 60 * 60 )) \
      || fail "Upstream image is less than 48 hours old: $ref"
  done < "$work/upstream"
}

verify_digest() {
  local digest=$1
  if [[ -z ${verified[$digest]:-} ]]; then
    ddsign verify "$repository@$digest"
    verified[$digest]=1
  fi
}

write_image_env() {
  printf 'JAVA_CI_BUILDER_REPO=%s\nJAVA_CI_BUILDER_PREFIX=%s-\n' "$repository" "$1" > "$image_env"
}

resolve() {
  local revision=${CI_BUILDER_SOURCE_SHA:-} key variant digest
  local found=0
  [[ $revision =~ ^[0-9a-f]{40}$ ]] || fail "CI_BUILDER_SOURCE_SHA must be a full Git commit SHA"
  mkdir -p "$source_dir"
  git -C "$source_dir" init --quiet
  git -C "$source_dir" fetch --quiet --depth=1 "$source_url" "$revision"
  git -C "$source_dir" checkout --quiet --detach "$revision"

  pin_images
  key=$(builder_key)
  printf '%s\n' "$key" > "$work/key"
  : > "$work/digests"
  for variant in "${variants[@]}"; do
    digest=$(registry_digest "$repository:$key-$variant")
    if [[ -n $digest ]]; then
      printf '%s %s\n' "$variant" "$digest" >> "$work/digests"
      found=$((found + 1))
    fi
  done
  printf 'Builder %s (%s): %s/%s variants in registry\n' "$key" "$revision" "$found" "${#variants[@]}"
  if (( found == ${#variants[@]} )); then
    while read -r variant digest; do
      verify_digest "$digest"
    done < "$work/digests"
    write_image_env "$key"
  else
    check_cooldown
  fi
}

amd64_only() {
  [[ $1 == 7 || $1 == ibm8 ]]
}

build() {
  local arch=${1:-} key variant image digest
  local missing=()
  [[ $arch == amd64 || $arch == arm64 ]] || fail "Unsupported architecture: $arch"
  if [[ -f $image_env ]]; then
    echo "Reusing the signed builder image set"
    return
  fi

  key=$(< "$work/key")
  for variant in "${variants[@]}"; do
    if [[ $arch == arm64 ]] && amd64_only "$variant"; then
      continue
    fi
    image=$repository:$key-$variant
    digest=$(registry_digest "$image")
    if [[ -z $digest ]]; then
      digest=$(registry_digest "$image-$arch")
      [[ -n $digest ]] || missing+=("$variant")
    fi
  done
  if (( ${#missing[@]} == 0 )); then
    echo "Reusing existing $arch images"
    return
  fi
  [[ -n ${ORACLE_JAVA8_TOKEN:-} ]] || fail "Set the protected ORACLE_JAVA8_TOKEN for cold builds"

  # shortcut: the upstream script builds the full platform set on a miss, use its per-target
  # mode when it supports one.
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
  [[ ! -f $image_env ]] || return 0
  local key variant tag image staging digest arch source
  local platforms sources
  key=$(< "$work/key")
  : > "$work/digests"
  for variant in "${variants[@]}"; do
    tag=$key-$variant
    digest=$(registry_digest "$repository:$tag")
    if [[ -z $digest ]]; then
      platforms=(amd64)
      if ! amd64_only "$variant"; then
        platforms+=(arm64)
      fi
      sources=()
      for arch in "${platforms[@]}"; do
        source=$(registry_digest "$repository:$tag-$arch")
        [[ -n $source ]] || fail "Missing $arch image for $variant"
        sources+=("$repository@$source")
      done
      staging=$repository:$tag-staging
      docker buildx imagetools create --prefer-index=false --tag "$staging" "${sources[@]}"
      digest=$(registry_digest "$staging")
      [[ -n $digest ]] || fail "Missing staged manifest: $staging"
      image=$repository@$digest
      if [[ -z ${verified[$digest]:-} ]]; then
        ddsign sign "$image"
        verify_digest "$digest"
      fi
      # Publish the immutable lookup tag only after its digest has been signed.
      crane tag "$image" "$tag"
    else
      verify_digest "$digest"
    fi
    printf '%s %s\n' "$variant" "$digest" >> "$work/digests"
  done
  write_image_env "$key"
}

case ${1:-} in
  resolve) resolve ;;
  build) build "${2:-}" ;;
  publish) publish ;;
  *) fail "Usage: $0 {resolve|build <amd64|arm64>|publish}" ;;
esac
