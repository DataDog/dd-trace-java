plugins {
  `java-library`
  `java-test-fixtures`
  id("dd-trace-java.module.bootstrap-component")
  id("dd-trace-java.config-groups")
}

description = "Configuration groups, sources and resolution"

dependencies {
  implementation(project(":components:environment"))
  compileOnly(libs.jsr305)

  testFixturesImplementation(libs.junit.jupiter)
  testFixturesCompileOnly(libs.jsr305)
}

// The sample groups of the tests bind keys that the real declaration file lacks or declares
// differently, such as DD_TRACE_OPENAI_ENABLED and DD_TRACE_AGENT_URL.
configGroups {
  declarations = file("src/test/declarations/supported-configurations.json")
  sourceSet(sourceSets.test)
}

// The coverage gate applies to the test fixtures too: other modules test with them.
tasks.withType<JacocoReportBase>().configureEach {
  sourceSets(sourceSets.testFixtures.get())
}
