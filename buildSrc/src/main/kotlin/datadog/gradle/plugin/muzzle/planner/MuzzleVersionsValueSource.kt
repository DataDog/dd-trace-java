package datadog.gradle.plugin.muzzle.planner

import datadog.gradle.plugin.muzzle.MuzzleDirective
import datadog.gradle.plugin.muzzle.MuzzleMavenRepoUtils
import org.eclipse.aether.DefaultRepositorySystemSession
import org.gradle.api.Describable
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

/** Rechecks an artifact's published versions once per build, including cache validation. */
internal abstract class MuzzleVersionsValueSource :
  ValueSource<List<String>, MuzzleVersionsValueSource.Parameters>,
  Describable {
  interface Parameters : ValueSourceParameters {
    val directive: Property<MuzzleDirective>
  }

  override fun getDisplayName() = "Muzzle versions"

  override fun obtain(): List<String> {
    val system = MuzzleMavenRepoUtils.newRepositorySystem()
    val session = DefaultRepositorySystemSession(MuzzleMavenRepoUtils.newRepositorySystemSession(system)).apply {
      // Keep metadata reads inside the ValueSource's input-tracking boundary.
      setConfigProperty("aether.metadataResolver.threads", 1)
    }
    return MuzzleMavenRepoUtils.resolveVersionRange(parameters.directive.get(), system, session, fetchAllVersions = true)
      .versions.map { it.toString() }
  }
}
