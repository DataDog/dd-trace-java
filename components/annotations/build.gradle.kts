plugins {
  id("dd-trace-java.module.platform-component")
}

description = "Class-retention annotations: perf and correctness contracts, and test visibility."

dependencies {
  testImplementation(libs.bundles.junit5)
}
