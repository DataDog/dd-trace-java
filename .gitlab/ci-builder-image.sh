#!/usr/bin/env bash
# Build the Java CI builder images from DataDog/dd-trace-java-docker-build into
# registry.ddbuild.io when the tags for the current key are missing.
# Run from the repository root:
#   build <amd64|arm64>  on a miss, build, test and push this architecture's
#                        images by digest (no tag)
#   publish              create the tags from those digests, sign and verify
#                        them, and write image.env for downstream jobs
set -euo pipefail
shopt -s inherit_errexit

readonly source_url=https://github.com/DataDog/dd-trace-java-docker-build.git
readonly repository=registry.ddbuild.io/ci/dd-trace-java
readonly work=.ci-builder
readonly source_dir=$work/source
# The build jobs pass these files to the publish job as artifacts.
readonly digests_dir=$PWD/$work/digests
readonly image_env=$work/image.env
# Set by build and publish from builder_key; names the tags <key>-<variant>.
key=
# Set by load_variants from the upstream build script.
variants=()
# Manifest digests resolved by all_tags_exist, indexed by variant.
declare -A tag_digests=()

fail() {
  printf '%s\n' "$*" >&2
  exit 1
}

# CI_BUILDER_SOURCE_REF is a branch or a full commit SHA.
resolve_source_sha() {
  local ref=${CI_BUILDER_SOURCE_REF:?Set CI_BUILDER_SOURCE_REF} sha
  if [[ $ref =~ ^[0-9a-f]{40}$ ]]; then
    echo "$ref"
    return
  fi
  sha=$(git ls-remote "$source_url" "refs/heads/$ref" | cut -f1)
  [[ -n $sha ]] || fail "Unknown branch $ref in $source_url"
  echo "$sha"
}

checkout_source() {
  rm -rf "$source_dir"
  mkdir -p "$source_dir"
  git -C "$source_dir" init --quiet
  git -C "$source_dir" fetch --quiet --depth=1 "$source_url" "$1"
  git -C "$source_dir" checkout --quiet --detach "$1"
}

# Hash the source commit and this script, so a change to either builds new
# images. Add future local Dockerfile patches or overlays here.
builder_key() {
  { echo "$1"; cat "${BASH_SOURCE[0]}"; } | sha256sum | cut -d' ' -f1
}

# Run the upstream build script with this repository's image names.
upstream_build() {
  (
    cd "$source_dir"
    DIGESTS_DIR=$digests_dir ./build --image-name "$repository" --tag-prefix "$key-" "$@"
  )
}

# Fill the variants array. An upstream build script without --list-variants
# prints nothing, which must not pass as "no images to check".
load_variants() {
  local listed
  listed=$(upstream_build --list-variants)
  [[ -n $listed ]] || fail "The upstream build script at $CI_BUILDER_SOURCE_REF lists no variants"
  mapfile -t variants <<< "$listed"
}

# Print the manifest digest, or nothing when the image is missing; any other
# registry error aborts. Callers in a condition must add "|| exit", because
# bash ignores set -e there.
registry_digest() {
  local out
  # The digest is the hash of the raw manifest; --raw skips fetching the
  # per-platform manifests and configs.
  if out=$(docker buildx imagetools inspect --raw "$1" 2> "$work/inspect.err" | sha256sum); then
    echo "sha256:${out%% *}"
  elif [[ $(< "$work/inspect.err") != "ERROR: $1: not found" ]]; then
    fail "Registry lookup failed for $1: $(< "$work/inspect.err")"
  fi
}

all_tags_exist() {
  local variant
  tag_digests=()
  for variant in "${variants[@]}"; do
    tag_digests[$variant]=$(registry_digest "$repository:$key-$variant") || exit
    [[ -n ${tag_digests[$variant]} ]] || return 1
  done
}

# GitLab restores each architecture's metadata even when publication failed.
reuse_uploaded_digests() {
  local arch=$1 metadata digest resolved
  local -A checked=()
  [[ -f $work/uploaded-$arch && $(< "$work/uploaded-$arch") == "$key" &&
     -s $work/digests-$arch.sha256 && -d $digests_dir ]] || return 1
  (cd "$digests_dir" && sha256sum --check --status "../digests-$arch.sha256") || return 1

  for metadata in "$digests_dir/$arch-"*.json; do
    digest=$(jq -r '."containerimage.digest" // empty' "$metadata") || return 1
    [[ $digest =~ ^sha256:[0-9a-f]{64}$ ]] || return 1
    [[ -z ${checked[$digest]:-} ]] || continue
    resolved=$(registry_digest "$repository@$digest") || exit
    [[ $resolved == "$digest" ]] || return 1
    checked[$digest]=1
  done
}

build() {
  local arch=${1:-} sha
  [[ $arch == amd64 || $arch == arm64 ]] || fail "Unsupported architecture: $arch"
  sha=$(resolve_source_sha)
  mkdir -p "$work"
  # Both architectures must build the same commit; publish checks it.
  echo "$sha" > "$work/source-sha-$arch"
  checkout_source "$sha"
  key=$(builder_key "$sha")
  load_variants

  if all_tags_exist; then
    echo "Reusing images for $key"
    return
  fi
  if reuse_uploaded_digests "$arch"; then
    echo "Reusing uploaded digests for $key ($arch)"
    return
  fi

  rm -f "$digests_dir/$arch-"*.json "$work/uploaded-$arch" "$work/digests-$arch.sha256"

  # The job image has no AWS CLI; install it only for this rare cold path.
  if ! command -v aws > /dev/null; then
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends awscli > /dev/null
  fi
  ORACLE_JAVA8_TOKEN=$(aws ssm get-parameter --region us-east-1 \
    --name ci.dd-trace-java.oracle_java8_token --with-decryption \
    --query "Parameter.Value" --output text)
  export ORACLE_JAVA8_TOKEN PLATFORM=linux/$arch
  # The default docker driver cannot push by digest.
  docker buildx create --driver docker-container --use --bootstrap > /dev/null
  upstream_build
  upstream_build --test
  upstream_build --push
  (cd "$digests_dir" && sha256sum "$arch-"*.json) > "$work/digests-$arch.sha256"
  echo "$key" > "$work/uploaded-$arch"
}

# Runs under a resource group, so the tag check below sees the result of any
# concurrent publisher for the same key and keeps its tags.
publish() {
  local sha variant digest identity
  local -A checked=()
  sha=$(< "$work/source-sha-amd64")
  [[ $(< "$work/source-sha-arm64") == "$sha" ]] ||
    fail "The amd64 and arm64 jobs resolved different commits of $CI_BUILDER_SOURCE_REF; start a new pipeline to rerun both build jobs"
  checkout_source "$sha"
  key=$(builder_key "$sha")
  load_variants

  if ! all_tags_exist; then
    compgen -G "$digests_dir/*.json" > /dev/null ||
      fail "Some $key tags are missing and this pipeline built no images; start a new pipeline to rerun both build jobs"
    if [[ ${CI_BUILDER_SKIP_COOLDOWN:-false} != true ]]; then
      upstream_build --check-cooldown
    fi
    upstream_build --merge
    all_tags_exist || fail "Some $key tags are missing after merging the images"
  fi

  # Sign the images merged above, and any left unsigned by a publish job that
  # failed after its merge. The aliases of base (8, 11, ...) share its digest.
  for variant in "${variants[@]}"; do
    digest=${tag_digests[$variant]}
    [[ -z ${checked[$digest]:-} ]] || continue
    checked[$digest]=1
    if ! ddsign verify --roles=ci "$repository@$digest"; then
      ddsign sign "$repository@$digest"
      ddsign verify --roles=ci "$repository@$digest"
    fi
  done

  # A rebuild can change the manifests without changing the source key.
  identity=$(
    for variant in "${variants[@]}"; do
      printf '%s=%s\n' "$variant" "${tag_digests[$variant]}"
    done | LC_ALL=C sort | sha256sum | cut -d' ' -f1
  )

  cat > "$image_env" <<EOT
JAVA_CI_BUILDER_REPO=$repository
JAVA_CI_BUILDER_PREFIX=$key-
ORG_GRADLE_PROJECT_ciBuilderImage=$identity
EOT
}

case ${1:-} in
  build) build "${2:-}" ;;
  publish) publish ;;
  *) fail "Usage: $0 {build <amd64|arm64>|publish}" ;;
esac
