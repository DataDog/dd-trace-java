package datadog.gradle.plugin.muzzle.planner

import datadog.gradle.plugin.muzzle.MuzzleDirective
import datadog.gradle.plugin.muzzle.MuzzleMavenRepoUtils
import org.eclipse.aether.artifact.Artifact
import org.eclipse.aether.artifact.DefaultArtifact
import org.eclipse.aether.resolution.VersionRangeRequest
import org.eclipse.aether.resolution.VersionRangeResult
import org.eclipse.aether.util.version.GenericVersionScheme
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/** Shares Maven planners within a build while isolating modules with different repository settings. */
internal abstract class MuzzleTaskPlannerService : BuildService<BuildServiceParameters.None> {
  private data class RepositorySettings(val repositories: List<List<Triple<String, String, String>>>)

  private data class VersionQuery(
    val group: String?,
    val module: String?,
    val repositories: List<Triple<String, String, String>>,
    val versions: String? = "[,)",
    val classifier: String? = null
  )

  private val versionLists = mutableMapOf<VersionQuery, Provider<List<String>>>()
  private val planners = mutableMapOf<RepositorySettings, MuzzleTaskPlanner>()

  /** Serializes cache access and planning so callers never use a Maven session concurrently. */
  @Synchronized
  fun plan(directives: List<MuzzleDirective>): List<MuzzleTaskPlan> {
    // Repository IDs can be reused for different URLs, so keep their local metadata separate.
    val settings = RepositorySettings(directives.map { it.additionalRepositories.toList() }.distinct())
    val planner = planners.getOrPut(settings) {
      val system = MuzzleMavenRepoUtils.newRepositorySystem()
      val session = MuzzleMavenRepoUtils.newRepositorySystemSession(system)
      MuzzleTaskPlanner.from(system, session)
    }
    return planner.plan(directives)
  }

  private fun versionList(query: VersionQuery, providers: ProviderFactory): Provider<List<String>> = versionLists.getOrPut(query) {
    providers.of(MuzzleVersionsValueSource::class.java) {
      parameters.directive.set(
        MuzzleDirective().apply {
          group = query.group
          module = query.module
          classifier = query.classifier
          versions = query.versions
          additionalRepositories = query.repositories.toMutableList()
        }
      )
    }
  }

  /**
   * Shares a published version list per artifact and repository set, with range-specific lookups when needed.
   * Version-list changes invalidate the graph; unchanged lists reuse its already sampled checks.
   */
  @Synchronized
  fun plan(directives: List<MuzzleDirective>, providers: ProviderFactory): List<MuzzleTaskPlan> = MuzzleTaskPlanner(object : MuzzleResolutionService {
    private val versionScheme = GenericVersionScheme()

    private fun range(directive: MuzzleDirective): VersionRangeResult {
      val artifact = DefaultArtifact(directive.group, directive.module, directive.classifier ?: "", "jar", directive.versions)
      val constraint = versionScheme.parseVersionConstraint(directive.versions)
      val versions = constraint.version?.let { listOf(it) } ?: run {
        val key = VersionQuery(directive.group, directive.module, directive.additionalRepositories.toList())
        val publishedVersions = versionList(key, providers).get().map { versionScheme.parseVersion(it) }
        publishedVersions.filter { constraint.containsVersion(it) }.ifEmpty {
          // Partial metadata may omit this range. Resolve it directly so the Maven retries can refresh it.
          versionList(key.copy(versions = directive.versions, classifier = directive.classifier), providers)
            .get().map { versionScheme.parseVersion(it) }
        }
      }
      return VersionRangeResult(VersionRangeRequest().setArtifact(artifact)).setVersions(versions)
    }

    override fun resolveArtifacts(directive: MuzzleDirective): Set<Artifact> = MuzzleMavenRepoUtils.muzzleDirectiveToArtifacts(directive, range(directive))

    override fun inverseOf(directive: MuzzleDirective): Set<MuzzleDirective> {
      val allVersions = range(
        MuzzleDirective().apply {
          group = directive.group
          module = directive.module
          versions = "[,)"
          additionalRepositories = directive.additionalRepositories
        }
      )
      return MuzzleMavenRepoUtils.inverseOf(directive, allVersions, range(directive))
    }
  }).plan(directives)
}
