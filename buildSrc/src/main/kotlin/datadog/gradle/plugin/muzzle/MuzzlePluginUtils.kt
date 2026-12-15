package datadog.gradle.plugin.muzzle

import datadog.gradle.plugin.testJvmConstraints.TestJvmConstraintsExtension
import org.gradle.api.Project
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSet.MAIN_SOURCE_SET_NAME
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.findByType
import org.gradle.kotlin.dsl.withType

internal val Project.mainSourceSet: SourceSet
  get() = extensions.findByType<SourceSetContainer>()
    ?.named(MAIN_SOURCE_SET_NAME)?.get()
    ?: error("sourceSets not found, it means that java plugin was not applied")

internal val Project.allMainSourceSet: List<SourceSet>
  get() = extensions.findByType<SourceSetContainer>()
    ?.filter { it.name.startsWith(MAIN_SOURCE_SET_NAME) }
    .orEmpty()

internal val Project.pathSlug: String
  get() = path.removePrefix(":").replace(':', '_')

/**
 * The enabled test tasks that run tests, with the runtime classpath of the source set they run and their JVM
 * constraints. Forked tasks are included, since they can have their own constraints.
 */
internal fun Project.testSuites(): List<SupportedVersions.TestSuite> {
  val sourceSets = extensions.findByType<SourceSetContainer>() ?: return emptyList()
  val testTasks = tasks.withType<Test>()
  // Read the names first: configuring a test task may register other tasks.
  return testTasks.names.mapNotNull { name ->
    val test = testTasks.getByName(name)
    if (!test.enabled) return@mapNotNull null
    val constraints = test.extensions.findByType<TestJvmConstraintsExtension>() ?: return@mapNotNull null
    val classesDirs = test.testClassesDirs?.files ?: return@mapNotNull null
    val sourceSet = sourceSets.firstOrNull { it.output.classesDirs.files == classesDirs } ?: return@mapNotNull null
    if (!runsTests(test, sourceSet)) return@mapNotNull null
    SupportedVersions.TestSuite(
      name,
      sourceSet.runtimeClasspathConfigurationName,
      constraints.minJavaVersion.orNull,
      constraints.maxJavaVersion.orNull,
      constraints.includeJdk.get(),
      constraints.excludeJdk.get(),
      constraints.forceJdk.get(),
    )
  }
}

/**
 * Whether the task's include and exclude patterns select a test source of the source set. For example, the
 * non-forked task of a suite whose tests are all `*ForkedTest` classes runs nothing.
 */
private fun Project.runsTests(test: Test, sourceSet: SourceSet): Boolean = sourceSet.allSource.srcDirs.filter { it.isDirectory }.any { dir ->
  fileTree(dir) {
    include(test.includes)
    exclude(test.excludes)
  }.any { SupportedVersions.isTestSource(it.nameWithoutExtension) }
}
