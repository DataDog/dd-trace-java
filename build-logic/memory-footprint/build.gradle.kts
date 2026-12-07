plugins {
  `java-gradle-plugin`
  `kotlin-dsl`
  `jvm-test-suite`
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }
}

gradlePlugin {
  plugins {
    create("memory-footprint") {
      id = "dd-trace-java.memory-footprint"
      implementationClass = "datadog.buildlogic.footprint.MemoryFootprintPlugin"
    }
    create("memory-footprint-fixture") {
      id = "dd-trace-java.memory-footprint-fixture"
      implementationClass = "datadog.buildlogic.footprint.MemoryFootprintFixturePlugin"
    }
  }
}

testing {
  suites {
    named<JvmTestSuite>("test") {
      useJUnitJupiter(libs.versions.junit5)
    }
  }
}
