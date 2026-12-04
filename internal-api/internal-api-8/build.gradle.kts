import datadog.gradle.configureCompiler
import de.thetaphi.forbiddenapis.gradle.CheckForbiddenApis

plugins {
  id("dd-trace-java.module.internal-api")
  id("dd-trace-java.jmh-conventions")
}

java {
  toolchain {
    languageVersion = JavaLanguageVersion.of(8)
  }
}

tasks.withType<JavaCompile>().configureEach {
  configureCompiler(8, JavaVersion.VERSION_1_8, "Uses sun.misc.SharedSecrets, JavaLangAccess and Unsafe")
}

tasks.named<CheckForbiddenApis>("forbiddenApisMain") {
  // The JVM running Forbidden APIs may lack Java 8's sun.misc classes.
  failOnMissingClasses = false
}

extra["minimumBranchCoverage"] = 0.7
extra["minimumInstructionCoverage"] = 0.8
extra["excludedClassesCoverage"] = listOf("datadog.trace.util.UnsafeUtils")
extra["excludedClassesBranchCoverage"] = listOf("datadog.trace.util.stacktrace.HotSpotStackWalker")

dependencies {
  api(project(":internal-api:internal-api-common"))

  testImplementation(testFixtures(project(":internal-api:internal-api-common")))
  testImplementation(libs.bundles.junit5)
  testImplementation(libs.bundles.mockito)
  jmhImplementation(project(":utils:test-utils"))
}

jmh {
  jmhVersion = libs.versions.jmh
  duplicateClassesStrategy = DuplicatesStrategy.EXCLUDE
}
