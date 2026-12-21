plugins {
  id("dd-trace-java.module.platform-component")
}

description = "Dependency-free string algorithms: string sets, canonicalization, substring views."

// The thresholds these classes had in internal-api, so moving them doesn't change what's enforced.
extra["minimumBranchCoverage"] = 0.7
extra["minimumInstructionCoverage"] = 0.8

dependencies {
  compileOnlyApi(project(":components:annotations"))
  api(project(":components:collections"))

  testImplementation(libs.bundles.junit5)
}
