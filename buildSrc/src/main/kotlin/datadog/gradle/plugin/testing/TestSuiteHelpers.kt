package datadog.gradle.plugin.testing

import datadog.gradle.plugin.testJvmConstraints.TestJvmConstraintsExtension
import org.codehaus.groovy.runtime.MethodClosure
import org.gradle.api.Project
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.testing.base.TestingExtension

internal fun Project.configureTestSuiteHelpers(): TestSuiteHelpers {
  val helpers = TestSuiteHelpers(this)
  // Groovy build scripts and Kotlin callers of the legacy helpers expect closures.
  extra["addTestSuite"] = MethodClosure(helpers, "addTestSuite")
  extra["addTestSuiteForDir"] = MethodClosure(helpers, "addTestSuiteForDir")
  extra["addTestSuiteExtendingForDir"] = MethodClosure(helpers, "addTestSuiteExtendingForDir")
  extra["addForkedTestTask"] = MethodClosure(helpers, "addForkedTestTask")
  return helpers
}

internal class TestSuiteHelpers(private val project: Project) {
  @JvmOverloads
  fun addTestSuite(testSuiteName: String, withForkedTest: Boolean = true) {
    addTestSuiteForDir(testSuiteName, testSuiteName, withForkedTest)
  }

  @JvmOverloads
  fun addTestSuiteForDir(testSuiteName: String, dirName: String, withForkedTest: Boolean = true) {
    addTestSuiteExtendingForDir(testSuiteName, "test", dirName, withForkedTest)
  }

  /**
   * Registers a suite using `src/<dirName>/` and inheriting configurations from the parent suite.
   * Set [withForkedTest] to false when the module declares its own forked suite or skips forked tests.
   */
  @JvmOverloads
  fun addTestSuiteExtendingForDir(
    testSuiteName: String,
    parentSuiteName: String,
    dirName: String,
    withForkedTest: Boolean = true
  ) {
    val isForkedSuite = testSuiteName.endsWith("ForkedTest")
    project.extensions.getByType<TestingExtension>().suites.register<JvmTestSuite>(testSuiteName) {
      sources {
        java.setSrcDirs(listOf("src/$dirName/java"))
        resources.setSrcDirs(listOf("src/$dirName/resources"))
        for (language in listOf("groovy", "kotlin", "scala")) {
          if (project.pluginManager.hasPlugin(language)) {
            val languageSources = extensions.getByName(language) as SourceDirectorySet
            languageSources.setSrcDirs(listOf("src/$dirName/$language"))
          }
        }
      }
    }

    val configurations = project.configurations
    for (suffix in listOf("CompileOnly", "Implementation", "RuntimeOnly", "AnnotationProcessor")) {
      val configuration = configurations.named("$testSuiteName$suffix")
      val parentConfiguration = configurations.named("$parentSuiteName$suffix")
      configuration.configure {
        extendsFrom(parentConfiguration.get())
      }
      if (isForkedSuite) {
        val nonForkedName = testSuiteName.replaceFirst("Forked", "")
        val nonForkedConfiguration = configurations.maybeCreate("$nonForkedName$suffix")
        configuration.configure {
          extendsFrom(nonForkedConfiguration)
        }
      }
    }

    val sourceSet = project.extensions.getByType<SourceSetContainer>().named(testSuiteName)
    project.tasks.register<Jar>("${testSuiteName}Jar") {
      dependsOn(project.tasks.named("${testSuiteName}Classes"))
      from(sourceSet.map { it.output })
      archiveClassifier.set(testSuiteName)
    }

    // Declare the project dependency before Gradle can lock the suite's dependency graph.
    project.dependencies.add(
      "${testSuiteName}Implementation",
      project.dependencies.project(mapOf("path" to project.path))
    )

    if (withForkedTest && !isForkedSuite) {
      addForkedTestTask(testSuiteName)
    }
  }

  /**
   * Registers a companion task that reuses the suite's classes, classpath and Java launcher.
   * The test convention selects the `*ForkedTest` classes and runs each in its own JVM.
   */
  fun addForkedTestTask(sourceSetName: String): TaskProvider<Test> {
    val taskName = if (sourceSetName == SourceSet.TEST_SOURCE_SET_NAME) {
      "forkedTest"
    } else {
      "${sourceSetName.removeSuffix("Test")}ForkedTest"
    }
    val suiteTask = project.tasks.named<Test>(sourceSetName)
    val suiteConstraints = suiteTask.map { it.extensions.getByType<TestJvmConstraintsExtension>() }
    val sourceSet = project.extensions.getByType<SourceSetContainer>().named(sourceSetName)
    return project.tasks.register<Test>(taskName) {
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      description = "Runs the '*ForkedTest' classes of the '$sourceSetName' source set, each in its own JVM."
      testClassesDirs = sourceSet.get().output.classesDirs
      classpath = sourceSet.get().runtimeClasspath
      // The test JVM constraints plugin can set the launcher when testJvm selects another JDK.
      javaLauncher.set(suiteTask.flatMap { it.javaLauncher })
      val constraints = extensions.getByType<TestJvmConstraintsExtension>()
      constraints.minJavaVersion.convention(suiteConstraints.flatMap { it.minJavaVersion })
      constraints.maxJavaVersion.convention(suiteConstraints.flatMap { it.maxJavaVersion })
      constraints.forceJdk.convention(suiteConstraints.flatMap { it.forceJdk })
      constraints.includeJdk.convention(suiteConstraints.flatMap { it.includeJdk })
      constraints.excludeJdk.convention(suiteConstraints.flatMap { it.excludeJdk })
      constraints.allowReflectiveAccessToJdk.convention(suiteConstraints.flatMap { it.allowReflectiveAccessToJdk })
      constraints.nativeImageCapable.convention(suiteConstraints.flatMap { it.nativeImageCapable })
    }
  }
}
