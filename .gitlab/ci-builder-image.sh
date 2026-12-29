#!/usr/bin/env bash
# Add Datadog certificates to the signed mirrored Java CI builder images when
# the derived images for the current key are missing.
# Run from the repository root:
#   build <amd64|arm64>  on a miss, build, test and push this architecture's
#                        images by digest (no tag)
#   publish              create the tags from those digests, sign and verify
#                        them, and write image.env for downstream jobs
set -euo pipefail
shopt -s inherit_errexit

readonly repository=registry.ddbuild.io/ci/dd-trace-java
readonly work=.ci-builder
readonly context=.gitlab/ci-builder-image
readonly ca_image=${CI_BUILDER_CA_IMAGE:?Set CI_BUILDER_CA_IMAGE}
readonly source_repository=${BUILDER_IMAGE_REPO:?Set BUILDER_IMAGE_REPO}
readonly source_prefix=${BUILDER_IMAGE_VERSION_PREFIX?Set BUILDER_IMAGE_VERSION_PREFIX}
# The build jobs pass these files to the publish job as artifacts.
readonly digests_dir=$PWD/$work/digests
readonly image_env=$work/image.env
# Set by build and publish from builder_key; names the tags <key>-<variant>.
key=
# Matches CI_VARIANTS in dd-trace-java-docker-build/scripts/get-image-digests.sh.
# The mirror publishes these variants, without the upstream "latest" variant.
readonly variants=(base 7 8 11 17 21 25 28 tip zulu8 zulu11 oracle8 ibm8 semeru8 semeru11 semeru17 graalvm17 graalvm21 graalvm25)
# Digest-pinned input references, loaded from an architecture's input snapshot.
declare -A inputs=()
# Manifest digests resolved by all_tags_exist, indexed by variant.
declare -A tag_digests=()

fail() {
  printf '%s\n' "$*" >&2
  exit 1
}

# Hash the resolved image references and local build inputs. Tracer changes
# outside this context do not rebuild the images.
builder_key() {
  {
    cat "$1"
    sha256sum "${BASH_SOURCE[0]}" "$context/Dockerfile" "$context/Certificates.java"
  } | sha256sum | cut -d' ' -f1
}

supports_arch() {
  [[ $2 == amd64 || ( $1 != 7 && $1 != ibm8 ) ]]
}

resolve_inputs() {
  local arch=$1 variant ref digest
  for variant in certificates "${variants[@]}"; do
    ref=$source_repository:$source_prefix$variant
    [[ $variant != certificates ]] || ref=$ca_image
    digest=$(registry_digest "$ref")
    [[ -n $digest ]] || fail "Missing input image: $ref"
    printf '%s=%s@%s\n' "$variant" "${ref%%@*}" "$digest"
  done | LC_ALL=C sort > "$work/inputs-$arch.txt"
}

# Print the registry's manifest digest, or nothing for a missing image. Callers
# in a condition must add "|| exit", because bash ignores set -e there.
registry_digest() {
  local out
  if out=$(docker buildx imagetools inspect --format '{{.Manifest.Digest}}' "$1" 2> "$work/inspect.err"); then
    [[ $out =~ ^sha256:[0-9a-f]{64}$ ]] || fail "Invalid manifest digest for $1: $out"
    echo "$out"
  elif [[ $(< "$work/inspect.err") != "ERROR: $1: not found" ]]; then
    fail "Registry lookup failed for $1: $(< "$work/inspect.err")"
  fi
}

load_inputs() {
  local variant ref
  inputs=()
  while IFS='=' read -r variant ref; do
    inputs[$variant]=$ref
  done < "$1"
}

verify_inputs() {
  local variant ref digest
  local -A checked=()
  for variant in certificates "${variants[@]}"; do
    ref=${inputs[$variant]}
    digest=${ref##*@}
    [[ -z ${checked[$digest]:-} ]] || continue
    checked[$digest]=1
    ddsign verify --roles=ci "$ref"
  done
}

all_tags_exist() {
  local variant
  tag_digests=()
  for variant in "${variants[@]}"; do
    tag_digests[$variant]=$(registry_digest "$repository:$key-$variant") || exit
    [[ -n ${tag_digests[$variant]} ]] || return 1
  done
}

build() {
  local arch=${1:-} variant ref digest local_image metadata
  local -A built=()
  [[ $arch == amd64 || $arch == arm64 ]] || fail "Unsupported architecture: $arch"
  mkdir -p "$work"
  rm -rf "$digests_dir/$arch"
  resolve_inputs "$arch"
  load_inputs "$work/inputs-$arch.txt"
  key=$(builder_key "$work/inputs-$arch.txt")
  verify_inputs

  if all_tags_exist; then
    echo "Reusing images for $key"
    return
  fi

  # The default docker driver cannot push by digest.
  docker buildx create --driver docker-container --use --bootstrap > /dev/null
  mkdir -p "$digests_dir/$arch"
  for variant in "${variants[@]}"; do
    supports_arch "$variant" "$arch" || continue
    ref=${inputs[$variant]}
    digest=${ref##*@}
    metadata=$digests_dir/$arch/$variant.json
    if [[ -n ${built[$digest]:-} ]]; then
      cp "${built[$digest]}" "$metadata"
      continue
    fi

    local_image=java-ci-builder:${digest#sha256:}-$arch
    local build_args=(--platform "linux/$arch" --provenance=false
      --build-arg "BASE_IMAGE=$ref" --build-arg "CA_IMAGE=${inputs[certificates]}")
    docker buildx build "${build_args[@]}" --load --tag "$local_image" "$context"
    docker run --rm --platform "linux/$arch" \
      --volume "$PWD/$context:/ci-builder:ro" "$local_image" bash -eu -c '
        curl --silent --show-error --output /dev/null --connect-timeout 10 --max-time 30 "$1"
        classes=$(mktemp -d)
        "$JAVA_8_HOME/bin/javac" -source 7 -target 7 -d "$classes" /ci-builder/Certificates.java
        "$JAVA_25_HOME/bin/java" -cp "$classes" Certificates check "$1"
      ' _ "$MAVEN_REPOSITORY_PROXY"
    docker buildx build "${build_args[@]}" \
      --output "type=image,name=$repository,push-by-digest=true,name-canonical=true,push=true" \
      --metadata-file "$metadata" "$context"
    built[$digest]=$metadata
  done
}

merge_images() {
  local variant arch file digest
  local -A digests=()
  # Validate the complete artifact set before creating any tags.
  for variant in "${variants[@]}"; do
    for arch in amd64 arm64; do
      supports_arch "$variant" "$arch" || continue
      file=$digests_dir/$arch/$variant.json
      [[ -f $file ]] || fail "Missing $arch/$variant build metadata; rerun both build jobs in a new pipeline"
      digest=$(jq -er '."containerimage.digest" | select(test("^sha256:[0-9a-f]{64}$"))' "$file") ||
        fail "Invalid image digest in $file"
      digests[$arch,$variant]=$digest
    done
  done
  for variant in "${variants[@]}"; do
    local sources=("$repository@${digests[amd64,$variant]}")
    if supports_arch "$variant" arm64; then
      sources+=("$repository@${digests[arm64,$variant]}")
    fi
    docker buildx imagetools create --tag "$repository:$key-$variant" "${sources[@]}"
  done
}

# Runs under a resource group, so the tag check below sees the result of any
# concurrent publisher for the same key and keeps its tags.
publish() {
  local variant digest identity
  local -A checked=()
  rm -f "$image_env"
  cmp -s "$work/inputs-amd64.txt" "$work/inputs-arm64.txt" ||
    fail "The amd64 and arm64 jobs resolved different input images; rerun both build jobs in a new pipeline"
  key=$(builder_key "$work/inputs-amd64.txt")

  if ! all_tags_exist; then
    merge_images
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
