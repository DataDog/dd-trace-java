# Java CI certificate layer

Every pipeline resolves the signed Java builder images in
`BUILDER_IMAGE_REPO`, with `BUILDER_IMAGE_VERSION_PREFIX` selecting their tags.
The defaults use the existing mirror's `ci-*` images. An upstream image PR
still needs its test images mirrored before its prefix can be selected here.
The upstream repository retains its image builds, cooldown and mirror promotion.

The local Dockerfile copies Datadog's internal CAs from `CI_BUILDER_CA_IMAGE`
and adds them to Ubuntu and every installed JDK. It preserves the JDKs' existing
roots, truststore formats, environment and default user. The certificate source
and installation follow the [Image Integrity User Guide](https://datadoghq.atlassian.net/wiki/spaces/SECENG/pages/2744681107/Image+Integrity+User+Guide).
Certificate files can contain bundles. The installer deduplicates their roots
and imports missing certificates in one keytool invocation per JDK truststore.

`build-ci-builder-image` runs on native amd64 and arm64 runners. Each job resolves
and verifies the same set of input images, records their digests, and checks for
the derived image tags. The key hashes these input references, the build script,
the Dockerfile and `Certificates.java`. Changes elsewhere in the tracer reuse
the existing images.

On a miss, the jobs build and test each distinct input image once per architecture,
reuse those results for aliases, and push untagged digests. The smoke checks test
CA installation and HTTPS access to the Maven proxy using curl and every JDK.
The Java probe enables TLS 1.2 so Java 7 can perform the handshake.

`publish-ci-builder-image` compares the input snapshots and serialises publication
with a resource group. It validates all build metadata before creating tags in
`registry.ddbuild.io/ci/dd-trace-java`. Variants are multi-platform except `7`
and `ibm8`, which contain only amd64. Publication signs and verifies the final
manifests, then writes the image repository, key prefix and Gradle cache identity
to the dotenv report. Interrupted signing can be retried without rebuilding.

The Gradle identity hashes sorted `variant=digest` pairs from the published
manifests. Rebuilding an incomplete image set can therefore invalidate Gradle
caches even when the image key stays the same. A complete existing tag set wins
over a concurrent build of the same key.

Validate the PR with a cold pipeline and a second pipeline using the same inputs.
The second pipeline must build and push no images. Check native pulls, signing,
the Java 7 publication check and dotenv inheritance before merging. Reverting the
consumer and image-preparation changes restores direct use of the signed mirror.
