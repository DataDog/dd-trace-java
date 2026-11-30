plugins {
  `java-library`
  id("dd-trace-java.module.internal-library")
}

extra.set("minimumInstructionCoverage", 0.8)
extra["excludedClassesCoverage"] = listOf(
  "datadog.trace.test.agent.decoder.v04.raw.*",
  "datadog.trace.test.agent.decoder.v05.raw.*",
  "datadog.trace.test.agent.decoder.v1.raw.*",
  "datadog.trace.test.agent.decoder.json.raw.*",
)

dependencies {
  implementation("org.msgpack:msgpack-core:0.8.24")
  implementation(libs.moshi)

  testImplementation(libs.bundles.junit5)
  testImplementation(project(":utils:test-utils"))
}
