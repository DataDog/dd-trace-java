# Tag registry: overlays for the other tracers

The `tag-conventions-<lang>.yaml` files at the repository root, for dotnet, go, nodejs, php, python and ruby, are **draft overlays** for the other Datadog tracers. Each has the same shape as `tag-conventions-java.yaml`, and each describes what that tracer would need from the shared `tag-conventions.yaml`: its own span types, the keys it routes, and its `legacy-names`.

They come from a sweep of each tracer's source on 2026-11-06, compared against the shared conventions, semantic-core's APM conventions, and the apm-tag-registry rulings of 2026-10-29. The per-tracer comparison notes are kept outside this repository.

**The build doesn't read these files.** The generator's only inputs are `tag-conventions.yaml` and `tag-conventions-java.yaml` (see `internal-api/build.gradle.kts`). Before they could be validated:
- each `legacy-names` section needs re-keying from semantic-core class names to registry concept ids;
- each tracer's team needs to review its span types and routed keys, which reflect one reading of the source.
