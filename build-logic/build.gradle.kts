plugins {
  base
  alias(libs.plugins.spotless)
  // Share the Kotlin plugin classloader across subprojects.
  `kotlin-dsl` apply false
}

// Formats the sources and build scripts of every build-logic project from here,
// so the projects share one configuration.
spotless {
  // The ktlint rules are in the repository .editorconfig. Spotless only tracks this build's
  // root .editorconfig, so point it at the repository one.
  val editorConfig = rootDir.resolve("../.editorconfig")
  kotlin {
    toggleOffOn()
    target("*/src/**/*.kt")
    targetExclude("*/src/*/resources/**")
    ktlint().setEditorConfigPath(editorConfig)
  }
  // The same Java formatting as the main build, in gradle/spotless.gradle.
  java {
    toggleOffOn()
    target("*/src/**/*.java")
    targetExclude("*/src/*/resources/**")
    removeUnusedImports()
    forbidWildcardImports()
    googleJavaFormat()
  }
  kotlinGradle {
    toggleOffOn()
    target("*.gradle.kts", "*/*.gradle.kts", "*/src/**/*.gradle.kts")
    targetExclude("*/src/*/resources/**")
    ktlint().setEditorConfigPath(editorConfig)
  }
}

tasks.check {
  dependsOn(subprojects.map { "${it.path}:check" })
}
