plugins {
  `java-library`
  `jvm-test-suite`
}

// The main build substitutes this project for the dependency that the
// dd-trace-java.config-groups convention adds, which matches these coordinates.
group = "datadog.buildlogic"
description = "Annotation processor that generates the config group implementations"

// javac loads the processor in the JDK of each compile task, which is JDK 8 for some modules.
tasks.compileJava {
  options.release = 8
  // Silences the warning of newer JDKs that release 8 is obsolete.
  options.compilerArgs.add("-Xlint:-options")
}

// The tests write their sources as text blocks, and run javac of the test JVM.
tasks.compileTestJava {
  options.release = 17
}

testing {
  suites {
    named<JvmTestSuite>("test") {
      useJUnitJupiter(libs.versions.junit5)
      dependencies {
        implementation(platform("org.junit:junit-bom:${libs.versions.junit5.get()}"))
        implementation(libs.assertj.core)
      }
    }
  }
}

// The jars that the component sources compile against, besides each other.
val componentLibraries = configurations.dependencyScope("componentLibraries")
val componentClasspath =
  configurations.resolvable("componentClasspath") {
    extendsFrom(componentLibraries.get())
    isTransitive = false
  }

dependencies {
  componentLibraries(libs.jsr305)
  componentLibraries(libs.forbiddenapis)
}

// The tests run the processor against the sources of the components that generated code uses,
// and check the parsing rules the processor copies from the config component against them,
// without depending on the components.
tasks.test {
  jvmArgumentProviders.add(
    objects.newInstance<ComponentSources>().apply {
      directories.from(
        layout.settingsDirectory.dir("../components/config/src/main/java"),
        layout.settingsDirectory.dir("../components/environment/src/main/java"),
        layout.settingsDirectory.dir("../components/annotations/src/main/java"),
      )
      classpath.from(componentClasspath)
    },
  )
}

/** Passes the component source directories and their classpath to the tests, tracked by content. */
abstract class ComponentSources : CommandLineArgumentProvider {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val directories: ConfigurableFileCollection

  @get:Classpath
  abstract val classpath: ConfigurableFileCollection

  override fun asArguments(): List<String> = listOf(
    "-Ddatadog.config.processor.sourcePath=${directories.asPath}",
    "-Ddatadog.config.processor.classpath=${classpath.asPath}",
  )
}
