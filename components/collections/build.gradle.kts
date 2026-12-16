plugins {
  id("dd-trace-java.module.platform-component")
}

description = "Dependency-free performance primitives: flat hashtables, chunked buffers, hashing."

// The thresholds these classes had in internal-api, so moving them doesn't change what's enforced.
extra["minimumBranchCoverage"] = 0.7
extra["minimumInstructionCoverage"] = 0.8

dependencies {
  compileOnlyApi(project(":components:annotations"))
  api(project(":components:function"))

  testImplementation(libs.bundles.junit5)
  testImplementation(project(":components:environment"))
  testImplementation(libs.jol.core)
}
