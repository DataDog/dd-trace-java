# Build the Java CI images on demand

The Java tracer's GitLab pipeline will build, publish and sign its own builder
images when their build inputs change. Most pipelines will resolve and reuse
the images already in the registry. A change to the Dockerfile and the tracer
CI that uses it can be tested together before either PR merges.

`DataDog/dd-trace-java-docker-build` remains the home of the Dockerfile, local
`./build` workflow, dependency updates and vulnerability reports. The tracer
pipeline checks out that repository in its image preparation jobs. Public
distribution of the finished images is a follow-up.

## 1. Pin the source and identify the build inputs

- Keep the approved image-source commit SHA in `.gitlab/ci-builder-image.yml`.
  To test a companion image PR, a maintainer starts a trusted pipeline with its
  reviewed commit SHA as the source override. After the image PR merges, update
  the default to the merged SHA. This preserves the two-PR workflow and lets a
  retried pipeline fetch the same sources.
- Reuse the image repository's `build` script for its targets, architecture
  matrix and smoke tests. Make the registry destination configurable in a
  companion PR and preserve the local build and test commands.
- Compute a SHA-256 over a stable, sorted list of input paths and contents.
  Start with `Dockerfile`, `.dockerignore` and `build`, and include any context
  files and explicit build arguments that affect the output. Include the
  effective upstream image digests and pinned tool versions. Keep version
  updates in the image source repository so dependency refreshes change the
  key deliberately. The tracer commit, source commit, documentation, build
  timestamps and credentials stay outside the key. Record source and image
  digests alongside the build for traceability.
- Use the hash as a tag prefix, with one tag per variant. Keep the existing
  base aliases and JVM variants. Build on native amd64 and arm64 runners and
  publish multi-platform manifests, with amd64-only manifests for `7` and
  `ibm8`. [Docker Buildx multi-platform builds](https://docs.docker.com/build/building/multi-platform/)

## 2. Resolve or build before Gradle jobs start

- Define the image preparation jobs and their variables in
  `.gitlab/ci-builder-image.yml`. Use `include:local` in `.gitlab-ci.yml`
  and declare the image preparation stage before `build` in the root stage
  list. Keep the image selection and artifact dependencies with the consumer
  jobs and templates. [GitLab local includes](https://docs.gitlab.com/ci/yaml/#includelocal)
- Run image preparation in a pre-existing CI image with Docker Buildx.
  Check for the expected signed manifests in `registry.ddbuild.io`. A hit skips
  Buildx. On a confirmed miss, build and smoke-test the missing outputs,
  publish their manifests, and sign the
  published digests before releasing consumers. Sign multi-platform indexes
  and any single-platform manifests used directly. Treat authentication and
  registry availability errors as job failures.
- Make hash tags immutable. Recheck under the publish lock so overlapping
  pipelines can reuse the same result. On retry, keep signed manifests already
  published and finish missing outputs. A partially published or unsigned
  image set keeps consumer jobs waiting until preparation succeeds.
- Keep registry writes, CI signing and the Oracle Java 8 build secret in
  trusted jobs. Fork builds that run in internal CI consume an approved signed
  image by digest. Verify that branch overrides and write credentials are
  unavailable to those jobs.
- Publish the image repository, hash prefix and manifest digests as pipeline
  artifacts. Follow the native pipeline's dotenv hand-off for the job
  `image:` value and confirm the runner resolves it before pulling on both
  architectures. Give every builder consumer a direct artifact dependency.
  Add it to the existing `needs` lists so the other build and test
  dependencies still apply. Check `build_tests`, `spotless` and
  `check-codeowners`, which start with `needs: []`. Also check
  `aggregate_test_counts`, the Java 7 publication check, the JVM matrix and
  release jobs. [GitLab dotenv inheritance](https://docs.gitlab.com/ci/variables/dotenv_variables/#pass-variables-to-later-jobs)
- Set `ORG_GRADLE_PROJECT_ciBuilderImage` from the selected variant's manifest
  digest before running Gradle. The existing `ciBuilderIdentity` input already
  adds the OS and architecture and applies to selected image-sensitive tasks.

## 3. Validate, switch and retire the mirror workflow

1. Build the first signed image set in parallel with the existing mirror path.
   Verify the build runners reach the upstream registries and package sources,
   and that consumers pull from the new registry location.
   Exercise a base build, the Java 7 publication check, amd64 and arm64 tests,
   and GraalVM native smoke tests. Inspect the expanded release and
   cache-warming job graph with the resolved image.
2. Run the same image inputs twice and confirm the second pipeline builds and
   pushes zero images. Change the Dockerfile or an effective build input to
   verify a miss. Change a tracer file or the builder README to verify reuse.
   Confirm image-sensitive Gradle tasks see the new digest and can reuse cached
   results on the next run with that digest. Exercise concurrent misses, a
   retry after partial publication and denied registry access.
3. Preserve the existing 48-hour upstream image cooldown before cutover.
   Scan the full image by digest on both architectures with Trivy on change.
   Rescan the approved digest on a schedule. Keep the vulnerability reports
   in `DataDog/dd-trace-java-docker-build` and verify the reports arrive there
   before switching off the scan of the old GHCR image.
4. Switch consumers after the signed-pull, cache and scan checks pass. Keep the
   old signed mirror available during rollout and while supported branches
   still use it. Roll back by restoring the previous source pin or selecting
   the old mirror during rollout. Confirm registry retention protects the
   images needed for active branches and rollback. Then retire the previous
   image build, tag and mirror-update workflows.
5. Record preparation time on the warm and cold paths. Compare the time to the
   first Gradle job with the current pipeline. The success criteria are zero
   builds and pushes on a hit, successful pulls of signed images on a miss,
   and a source update that reaches tracer CI without a mirror PR.
