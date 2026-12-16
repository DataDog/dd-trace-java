plugins {
  `kotlin-dsl`
}

java {
  sourceCompatibility = JavaVersion.VERSION_1_8
  targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
  }
}

dependencies {
  // Only for the option names of the config group processor, compile-time constants that the
  // Kotlin compiler inlines, so the processor stays off the plugin classpath.
  compileOnly(project(":config-processor"))
}
