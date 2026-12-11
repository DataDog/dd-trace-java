package datadog.gradle.plugin.version

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.logging.Logging
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.kotlin.dsl.property
import javax.inject.Inject

class TracerVersionPlugin @Inject constructor(
  private val providerFactory: ProviderFactory,
) : Plugin<Project> {
  private val logger = Logging.getLogger(TracerVersionPlugin::class.java)

  override fun apply(targetProject: Project) {
    if (targetProject.rootProject != targetProject) {
      throw IllegalStateException("Only root project can apply plugin")
    }
    targetProject.extensions.create("tracerVersion", TracerVersionExtension::class.java)
    val extension = targetProject.extensions.getByType(TracerVersionExtension::class.java)

    extension.detectDirty.set(
      providerFactory.gradleProperty("tracerVersion.dirtiness")
        .map { it.trim().toBoolean() }
        .orElse(false)
    )

    extension.versionQualifier.set(
      providerFactory.gradleProperty("tracerVersion.qualifier")
    )

    val theVersion = versionProvider(targetProject, extension)
    targetProject.allprojects {
      version = theVersion
    }
  }

  private fun versionProvider(
    targetProject: Project,
    extension: TracerVersionExtension
  ): String {
    val repoWorkingDirectory = targetProject.rootDir

    val buildVersion: String = if (!repoWorkingDirectory.resolve(".git").exists()) {
      // Not a git repository
      extension.defaultVersion.get()
    } else {
      val git = GitVersion(providerFactory, repoWorkingDirectory)
      val releaseBranch = currentBranchProvider(git).get().startsWith(RELEASE_BRANCH_PREFIX)
      val description = git.describe(extension, firstParent = releaseBranch).get()
      versionFromTag(description, extension, releaseBranch, ::isReleaseTag) ?: extension.defaultVersion.get()
    }

    logger.lifecycle("Tracer build version: {}", buildVersion)
    return buildVersion
  }

  private fun currentBranchProvider(git: GitVersion): Provider<String> = git.command("rev-parse", "--abbrev-ref", "HEAD").zip(
    providerFactory.environmentVariable("CI_COMMIT_BRANCH").orElse("")
  ) { gitBranch, ciBranch ->
    // GitLab checks out a detached HEAD, where git reports "HEAD" instead of the branch name.
    // Pipelines that don't set CI_COMMIT_BRANCH to the release branch itself (merge requests,
    // merge queue working branches) still get the next minor version.
    if (gitBranch == "HEAD" && ciBranch.isNotBlank()) ciBranch else gitBranch
  }

  /**
   * Checks whether a build checked out on that exact tag may use it as the release version.
   *
   * In GitLab, only the pipeline of the tag itself builds a release version. Other pipelines on
   * the tagged commit, like the master or release branch ones, build the next pre-release version,
   * so they never publish the release a second time.
   *
   * @param tag the tag, with its prefix
   * @return whether the tag can be used as the release version
   */
  private fun isReleaseTag(tag: String): Boolean = !providerFactory.environmentVariable("GITLAB_CI").isPresent ||
    tag == providerFactory.environmentVariable("CI_COMMIT_TAG").orNull

  open class TracerVersionExtension @Inject constructor(objectFactory: ObjectFactory) {
    val defaultVersion = objectFactory.property(String::class)
      .convention("0.1.0-SNAPSHOT")
    val tagVersionPrefix = objectFactory.property(String::class)
      .convention("v")
    val useSnapshot = objectFactory.property(Boolean::class)
      .convention(true)
    val detectDirty = objectFactory.property(Boolean::class)
    val versionQualifier = objectFactory.property(String::class)
  }
}
