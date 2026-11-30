plugins {
  `java-library`
  id("dd-trace-java.module.internal-library")
}

extra["excludedClassesCoverage"] = listOf(
  "datadog.trace.api.time.ControllableTimeSource:",
  "datadog.trace.api.time.SystemTimeSource"
)

dependencies {
  testImplementation(project(":utils:test-utils"))
}
