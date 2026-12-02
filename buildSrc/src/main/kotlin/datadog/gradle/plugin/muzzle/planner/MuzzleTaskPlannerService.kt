package datadog.gradle.plugin.muzzle.planner

import datadog.gradle.plugin.muzzle.MuzzleDirective
import datadog.gradle.plugin.muzzle.MuzzleMavenRepoUtils
import datadog.gradle.plugin.muzzle.MuzzleVersionUtils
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
    val repositories: List<Triple<String, String, String>>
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

  /**
   * Shares providers so cache validation performs one lookup per artifact and repository set.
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
        val publishedVersions = versionLists.getOrPut(key) {
          providers.of(MuzzleVersionsValueSource::class.java) {
            parameters.directive.set(
              MuzzleDirective().apply {
                group = key.group
                module = key.module
                versions = "[,)"
                additionalRepositories = key.repositories.toMutableList()
              }
            )
          }
        }
        publishedVersions.get().map { versionScheme.parseVersion(it) }.filter { constraint.containsVersion(it) }
      }
      check(versions.isNotEmpty()) { "Muzzle version range resolution failed for $artifact: no matching versions" }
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
      allVersions.versions.removeAll(range(directive).versions.toSet())
      return MuzzleVersionUtils.filterAndLimitVersions(allVersions, directive.skipVersions, directive.includeSnapshots)
        .map { directive.inverse(it.toString()) }.toSet()
    }
  }).plan(directives)
}
