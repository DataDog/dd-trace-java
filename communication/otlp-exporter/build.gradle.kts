plugins {
  `java-library`
  id("dd-trace-java.module.internal-library")
}

description = "otlp-exporter"

dependencies {
  api(project(":communication"))

  testImplementation(libs.bundles.junit5)
}
