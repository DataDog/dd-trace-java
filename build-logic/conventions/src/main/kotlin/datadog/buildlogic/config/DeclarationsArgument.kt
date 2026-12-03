package datadog.buildlogic.config

import datadog.config.processor.ConfigGroupProcessor.DECLARATIONS_OPTION
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider

/**
 * Passes the declaration file to the config group processor. The file is an input of the compile
 * task by content only, so its absolute path stays out of the build cache key.
 */
class DeclarationsArgument(
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  val declarations: Provider<RegularFile>,
) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> = listOf("-A$DECLARATIONS_OPTION=${declarations.get().asFile.absolutePath}")
}
