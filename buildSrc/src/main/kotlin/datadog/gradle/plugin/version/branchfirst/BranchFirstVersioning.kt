package datadog.gradle.plugin.version.branchfirst

import com.github.zafarkhaja.semver.Version
import datadog.gradle.plugin.version.GitVersion
import datadog.gradle.plugin.version.RELEASE_BRANCH_PREFIX
import datadog.gradle.plugin.version.TracerVersionPlugin.TracerVersionExtension
import datadog.gradle.plugin.version.formatVersion
import datadog.gradle.plugin.version.versionFromTag
import org.gradle.api.GradleException

/**
 * Before its first final tag, a release line counts candidate commits from its recorded cut.
 * The first build can receive the cut SHA as a Gradle property before it is committed on the
 * release branch. Release checkouts must contain the relevant tags and their first-parent history.
 */
internal class BranchFirstVersioning(private val git: GitVersion) {
  fun version(
    branch: String,
    extension: TracerVersionExtension,
    isReleaseTag: (String) -> Boolean,
    releaseCut: String?,
    nextDevelopment: String?,
  ): String {
    val line = ReleaseLine.fromBranch(branch)
    if (line != null) {
      return releaseLineVersion(line, extension, isReleaseTag, releaseCut)
    }

    val releaseBranch = branch.startsWith(RELEASE_BRANCH_PREFIX)
    val description = git.describe(extension, firstParent = releaseBranch).get()
    return versionFromTag(description, extension, releaseBranch, isReleaseTag) {
      nextDevelopmentVersion(it, nextDevelopment)
    } ?: extension.defaultVersion.get()
  }

  private fun releaseLineVersion(
    line: ReleaseLine,
    extension: TracerVersionExtension,
    isReleaseTag: (String) -> Boolean,
    releaseCut: String?,
  ): String {
    val prefix = extension.tagVersionPrefix.get()
    val tagStem = "$prefix$line."
    val description = git.describe(
      extension,
      firstParent = true,
      match = "$tagStem[0-9]*",
      exclude = "$tagStem*[!0-9]*",
      always = true,
    ).get()
    return versionFromTag(description, extension, releaseBranch = true, isReleaseTag) ?: firstReleaseCandidateVersion(
      line,
      commitsSinceCut(line, releaseCut),
      extension.versionQualifier.orNull,
      description.endsWith("-dirty"),
      extension.useSnapshot.get(),
    )
  }

  private fun commitsSinceCut(line: ReleaseLine, releaseCut: String?): Int {
    val cut = releaseCut?.trim()?.lowercase().orEmpty()
    if (!COMMIT_SHA.matches(cut)) {
      throw GradleException("Set $RELEASE_CUT_PROPERTY to the full commit SHA of the cut for $RELEASE_BRANCH_PREFIX$line.x")
    }
    if (git.command("rev-parse", "--verify", "--quiet", "$cut^{commit}", ignoreFailure = true).get() == cut) {
      val count = git.command("rev-list", "--count", "--first-parent", "$cut..HEAD").get().toInt()
      // HEAD~count must be the cut itself to distinguish first-parent history from merged history.
      if (git.command("rev-parse", "--verify", "--quiet", "HEAD~$count", ignoreFailure = true).get() == cut) {
        return count
      }
    }
    throw GradleException(
      "$RELEASE_CUT_PROPERTY ($cut) is not on the first-parent history of $RELEASE_BRANCH_PREFIX$line.x. " +
        "Check the cut SHA and fetch the release branch history and tags.",
    )
  }

  companion object {
    const val RELEASE_CUT_PROPERTY = "tracerVersion.releaseCut"
    const val NEXT_DEVELOPMENT_PROPERTY = "tracerVersion.nextDevelopment"

    private val COMMIT_SHA = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")

    fun nextDevelopmentVersion(lastTagVersion: Version, nextDevelopment: String?): Version {
      val nextMinor = lastTagVersion.nextMinorVersion()
      val recorded = nextDevelopment?.trim()?.ifBlank { null } ?: return nextMinor
      val recordedVersion = try {
        Version.parse(recorded)
      } catch (e: RuntimeException) {
        throw GradleException("Invalid $NEXT_DEVELOPMENT_PROPERTY version: $recorded", e)
      }
      return maxOf(nextMinor, recordedVersion)
    }

    fun firstReleaseCandidateVersion(
      line: ReleaseLine,
      commitsSinceCut: Int,
      qualifier: String?,
      dirty: Boolean,
      useSnapshot: Boolean,
    ): String = formatVersion(Version.of(line.major.toLong(), line.minor.toLong(), 0), qualifier, "-rc.$commitsSinceCut", dirty, useSnapshot)
  }
}
