plugins {
  `java-library`
  `java-test-fixtures`
  id("dd-trace-java.module.bootstrap-component")
}

description = "Configuration groups, sources and resolution"

dependencies {
  implementation(project(":components:environment"))
  compileOnly(libs.jsr305)

  testFixturesImplementation(libs.junit.jupiter)
  testFixturesCompileOnly(libs.jsr305)
}

// The coverage gate applies to the test fixtures too: other modules test with them.
tasks.withType<JacocoReportBase>().configureEach {
  sourceSets(sourceSets.testFixtures.get())
}
