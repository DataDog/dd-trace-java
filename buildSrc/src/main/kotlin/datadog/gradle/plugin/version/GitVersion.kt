package datadog.gradle.plugin.version

import com.github.zafarkhaja.semver.Version
import datadog.gradle.plugin.version.TracerVersionPlugin.TracerVersionExtension
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import java.io.File

internal class GitVersion(private val providers: ProviderFactory, private val directory: File) {
  fun command(vararg args: String, ignoreFailure: Boolean = false): Provider<String> = providers.of(GitCommandValueSource::class.java) {
    parameters {
      gitCommand.add("git")
      gitCommand.addAll(*args)
      workingDirectory.set(directory)
      this.ignoreFailure.set(ignoreFailure)
    }
  }

  fun describe(
    extension: TracerVersionExtension,
    firstParent: Boolean,
    match: String = "${extension.tagVersionPrefix.get()}[0-9].[0-9]*.[0-9]*",
    exclude: String? = null,
    always: Boolean = false,
  ): Provider<String> {
    val args = mutableListOf("describe", "--abbrev=8", "--tags", "--match=$match")
    if (exclude != null) {
      args += "--exclude=$exclude"
    }
    if (firstParent) {
      args += "--first-parent"
    }
    if (always) {
      args += "--always"
    }
    if (extension.detectDirty.getOrElse(false)) {
      args += "--dirty"
    }
    return command(*args.toTypedArray())
  }
}

internal const val RELEASE_BRANCH_PREFIX = "release/v"

private val logger = Logging.getLogger(GitVersion::class.java)
private val commitsSinceTag = Regex("^-(\\d+)-g[0-9a-f]+")

internal fun versionFromTag(
  description: String,
  extension: TracerVersionExtension,
  releaseBranch: Boolean,
  isReleaseTag: (String) -> Boolean,
  developmentVersion: (Version) -> Version = { it.nextMinorVersion() },
): String? {
  logger.info("Git describe output: {}", description)

  val prefix = extension.tagVersionPrefix.get()
  val tag = Regex("${Regex.escape(prefix)}(\\d+\\.\\d+\\.\\d+)(.*)").matchEntire(description) ?: return null
  val (tagVersion, trailer) = tag.destructured
  val version = Version.parse(tagVersion)
  val useSnapshot = extension.useSnapshot.get()
  val (buildVersion, suffix) = when {
    trailer.isBlank() && isReleaseTag("$prefix$tagVersion") -> version to ""
    releaseBranch -> version.nextPatchVersion() to "-rc.${commitsSinceTag.find(trailer)?.groupValues?.get(1)?.toInt() ?: 0}"
    else -> developmentVersion(version) to if (useSnapshot || trailer.isBlank()) "-SNAPSHOT" else trailer
  }

  return formatVersion(buildVersion, extension.versionQualifier.orNull, suffix, trailer.endsWith("-dirty"), useSnapshot)
}

internal fun formatVersion(version: Version, qualifier: String?, suffix: String, dirty: Boolean, useSnapshot: Boolean): String = buildString {
  append(version.toString())
  if (!qualifier.isNullOrBlank()) {
    append("-").append(qualifier)
  }
  append(suffix)
  if (dirty) {
    append(if (useSnapshot) "-DIRTY" else "-dirty")
  }
}
