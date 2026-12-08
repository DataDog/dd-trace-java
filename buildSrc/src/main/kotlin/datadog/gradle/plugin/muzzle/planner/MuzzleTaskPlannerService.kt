package datadog.gradle.plugin.muzzle.planner

import datadog.gradle.plugin.muzzle.MuzzleDirective
import datadog.gradle.plugin.muzzle.MuzzleMavenRepoUtils
import datadog.gradle.plugin.muzzle.MuzzleMavenRepoUtils.ALL_VERSIONS
import org.eclipse.aether.artifact.Artifact
import org.eclipse.aether.artifact.DefaultArtifact
import org.eclipse.aether.resolution.VersionRangeRequest
import org.eclipse.aether.resolution.VersionRangeResult
import org.eclipse.aether.util.version.GenericVersionScheme
import org.eclipse.aether.version.Version
import org.eclipse.aether.version.VersionConstraint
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
    val versions: String? = ALL_VERSIONS,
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

    private fun publishedVersions(directive: MuzzleDirective, constraint: VersionConstraint): List<Version> {
      val key = VersionQuery(directive.group, directive.module, directive.additionalRepositories.toList())
      val sharedVersions = versionList(key, providers).get().map(versionScheme::parseVersion)
      if (constraint.version != null || sharedVersions.any(constraint::containsVersion)) {
        return sharedVersions
      }
      // Retry the full lookup until it contains the requested range for both pass and inverse checks.
      return versionList(key.copy(versions = directive.versions, classifier = directive.classifier), providers)
        .get().map(versionScheme::parseVersion)
    }

    private fun range(directive: MuzzleDirective, versions: List<Version>): VersionRangeResult {
      val artifact = DefaultArtifact(directive.group, directive.module, directive.classifier ?: "", "jar", directive.versions)
      return VersionRangeResult(VersionRangeRequest().setArtifact(artifact)).setVersions(versions)
    }

    override fun resolveArtifacts(directive: MuzzleDirective): Set<Artifact> {
      val constraint = versionScheme.parseVersionConstraint(directive.versions)
      val versions = constraint.version?.let { listOf(it) }
        ?: publishedVersions(directive, constraint).filter(constraint::containsVersion)
      return MuzzleMavenRepoUtils.muzzleDirectiveToArtifacts(directive, range(directive, versions))
    }

    override fun inverseOf(directive: MuzzleDirective): Set<MuzzleDirective> {
      val constraint = versionScheme.parseVersionConstraint(directive.versions)
      val versions = publishedVersions(directive, constraint)
      return MuzzleMavenRepoUtils.inverseOf(
        directive,
        range(directive, versions),
        range(directive, versions.filter(constraint::containsVersion))
      )
    }
  }).plan(directives)
}
