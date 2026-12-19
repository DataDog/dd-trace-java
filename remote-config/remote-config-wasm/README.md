# remote-config-wasm

Remote configuration engine backed by the shared libdatadog WASM reactor
(`bindings/wasm/remote-config-poc` in the libdatadog repository), implementing the same
`ConfigurationPoller` contract as `remote-config-core`. The guest owns TUF state, request
building and change detection; this module supplies HTTP through the tracer's OkHttp client
and dispatches raw config bytes to the existing `ProductListener` model.

## Layout

- `maven-dist` — git submodule (the distribution repository's `gh-pages` branch) holding
  the published AOT artifact's Maven layout; the default build resolves
  `io.github.bantonsson:remote-config-wasm-aot` from this directory, so CI needs no maven
  egress. Updated whenever a new artifact is published.
- `datadog.remoteconfig.WasmConfigurationPoller` — the `ConfigurationPoller` implementation
  and the `Product`/`Capabilities` translation to the upstream guest enums.
- `datadog.remoteconfig.OkHttpTransport` — the `HttpTransport` bridge over the shared
  OkHttp client.

## Build

By default the module resolves the **published AOT artifact** — the machine classes,
`RemoteConfig.meta` and the `com.datadoghq.remoteconfig.poc` host library — through the
`maven-dist` git submodule (the distribution repository's `gh-pages` branch, which holds
the Maven layout) with the GitHub Pages URL as fallback for clones without submodules;
both are declared in `gradle/repositories.gradle`:

```kotlin
implementation("io.github.bantonsson:remote-config-wasm-aot:0.1.0+b4106c4")
```

CI checks out submodules (`GIT_SUBMODULE_STRATEGY: normal`), so the artifact arrives with
the git fetch and the build needs no maven egress for this group. The jar carries a
provenance record (`remote-config-aot.json`: wasm sha256, libdatadog revision, Endive and
wasm-opt versions). The artifact is built and published from the libdatadog crate's Java
host (`bindings/wasm/remote-config-poc`), with the version encoding the libdatadog
revision (`<base>+<short-sha>`). To consume a new revision, publish the artifact, then
update the `maven-dist` submodule pin (`git submodule update --remote
remote-config/remote-config-wasm/maven-dist`) alongside the `publishedAot` coordinate in
`build.gradle.kts`.

### CI

The build resolves the published artifact and needs no wasm toolchain, so CI
provisions none. The module's
tests skip on Java 8 images (`testJvmConstraints` min 11) because the Endive host
runtime and the AOT machine classes are class-file v55.

## Status

Default engine since this branch: `SharedCommunicationObjects` builds
`WasmConfigurationPoller` whenever `dd.remote_config.wasm.enabled` is set (the
default; a PoC-internal property, not a registered public configuration), falling
back to `DefaultConfigurationPoller` when the flag is explicitly
disabled or the JVM is older than Java 11 (the Endive host runtime and the AOT
machine classes are class-file v55). Known gaps: polling-rate hints are not
surfaced from the guest, and client state does not survive tracer restarts.
Parity tests against the original poller specification are pending (Phase 2).
