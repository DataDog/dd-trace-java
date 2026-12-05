package datadog.gradle.plugin.version

import org.checkerframework.checker.units.qual.g
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.property
import javax.inject.Inject

abstract class WriteVersionFile @Inject constructor(
  providerFactory: ProviderFactory,
  layout: ProjectLayout,
  objects: ObjectFactory,
) : DefaultTask() {

  @get:Input
  val version: Property<String> = objects.property<String>()
    .convention(providerFactory.provider { project.version.toString() })

  @get:Input
  val gitHash: Property<String> = objects.property<String>()
    .convention(
      providerFactory.of(GitCommandValueSource::class.java) {
        parameters {
          gitCommand.addAll("git", "rev-parse", "HEAD")
          workingDirectory.set(layout.projectDirectory)
        }
      }
    )

  /**
   * Whether tracked files differ from HEAD. A dirty build must not claim to be the commit it was
   * built from, so the stamp then carries [DIRTY_SUFFIX].
   */
  @get:Input
  val dirty: Property<Boolean> = objects.property<Boolean>()
    .convention(
      providerFactory.of(GitCommandValueSource::class.java) {
        parameters {
          gitCommand.addAll("git", "status", "--porcelain", "--untracked-files=no")
          workingDirectory.set(layout.projectDirectory)
        }
      }.map { it.isNotEmpty() }
    )

  @get:Input
  val gitHashTruncation: Property<Int> = objects.property<Int>()
    .convention(10)

  @get:Input
  val projectName: Property<String> = objects.property<String>()
    .convention(project.name)

  @get:OutputDirectory
  val outputDirectory: DirectoryProperty = objects.directoryProperty()
    .convention(layout.buildDirectory.dir("generated/version"))

  @TaskAction
  fun writeVersionFile() {
    val versionFile = outputDirectory.file("${projectName.get()}.version").get().asFile
    versionFile.parentFile.mkdirs()
    val suffix = if (dirty.get()) DIRTY_SUFFIX else ""
    versionFile.writeText("${version.get()}~${gitHash.get().take(gitHashTruncation.get())}$suffix")
  }

  companion object {
    const val DIRTY_SUFFIX = "-dirty"
  }
}
