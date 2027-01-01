plugins {
  `java-library`
  id("dd-trace-java.module.internal-library")
}

// The Endive host runtime and the AOT machine classes are class-file v55, so the
// engine tests cannot run on Java 8 (the rest of the module still emits Java 8
// bytecode for the poller itself, matching internal-api-9's split)
testJvmConstraints {
  minJavaVersion = JavaVersion.VERSION_11
}

java {
  toolchain {
    languageVersion = JavaLanguageVersion.of(11)
  }
}

// ---------------------------------------------------------------------------
// WASM remote-config engine artifact
//
// The module resolves the published AOT artifact (machine classes, stripped
// module, host library) from the maven-dist git submodule (the distribution
// repository's gh-pages branch), so the build needs no wasm toolchain and no
// maven egress. The artifact is built and published from the libdatadog crate's
// Java host (bindings/wasm/remote-config-poc); the GitHub Pages URL is the
// fallback for clones without submodules (see gradle/repositories.gradle).
// ---------------------------------------------------------------------------

/** Coordinates of the published AOT artifact (provenance: remote-config-aot.json in the jar). */
val publishedAot = "io.github.bantonsson:remote-config-wasm-aot:0.1.0+b4106c4"

// Coverage: com.datadoghq.remoteconfig.poc is third-party code with AOT class
// names that vary per wasm build, so exclude the whole package. The poller runs
// at lower minimums than the repo default: the guest drives the poll loop, and
// the remaining paths (error logging, listener corner cases) need long failure
// sequences to reach.
extra["minimumBranchCoverage"] = 0.6
extra["minimumInstructionCoverage"] = 0.8
extra["excludedClassesCoverage"] =
  listOf(
    // vendored libdatadog host library + generated AOT reactor classes (wasm function bodies)
    "com.datadoghq.remoteconfig.poc.*",
  )

extra["excludedClassesInstructionCoverage"] = listOf(
  "datadog.remoteconfig.OkHttpTransport",
  "datadog.remoteconfig.OkHttpTransport.1",
)

extra["excludedClassesBranchCoverage"] = listOf(
  // GET-without-body branch only triggers if the guest ever sends a bodyless request
  "datadog.remoteconfig.OkHttpTransport",
  "datadog.remoteconfig.OkHttpTransport.1",
)

// The repo pins javadoc to JDK 8, but the poller documents against the Endive host
// runtime, which is Java 11 bytecode (class file v55)
tasks.named<Javadoc>("javadoc") {
  javadocTool = javaToolchains.javadocToolFor {
    languageVersion.set(JavaLanguageVersion.of(11))
  }
  // The repo-wide javadoc config links the JDK 8 API docs, and the forked javadoc
  // process has no proxy configuration; skip external links for this module
  (options as org.gradle.external.javadoc.StandardJavadocDocletOptions).links = emptyList()
}

dependencies {
  // machine classes, RemoteConfig.meta, host library; POM adds org.json and run.endive 1.2.0
  implementation(publishedAot)
  // The AOT POM declares the Endive host API at runtime scope only; the poller wires
  // WasiPreview1 and the reactor instance directly, so it needs them at compile time.
  implementation("run.endive:runtime:1.2.0")
  implementation("run.endive:wasi:1.2.0")
  implementation("run.endive:log:1.2.0")

  api(project(":remote-config:remote-config-api"))

  // ParsedConfigKey and PollingHinterNoop for change dispatch
  implementation(project(":remote-config:remote-config-core"))
  implementation(project(":internal-api"))
  implementation(project(":utils:logging-utils"))

  implementation(libs.slf4j)
  implementation(libs.datadog.okhttp)

  testImplementation(project(":utils:test-utils"))
  testImplementation(libs.bundles.junit5)
  testImplementation(libs.bundles.mockito)
  testImplementation(libs.assertj.core)
}
