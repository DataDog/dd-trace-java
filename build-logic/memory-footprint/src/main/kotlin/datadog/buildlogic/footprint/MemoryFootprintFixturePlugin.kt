package datadog.buildlogic.footprint

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.VerificationType
import org.gradle.api.model.ObjectFactory
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.language.base.plugins.LifecycleBasePlugin

private const val FIXTURE_TYPE = "memory-footprint-fixture"

internal fun AttributeContainer.footprintFixtureAttributes(objects: ObjectFactory) {
  attribute(Category.CATEGORY_ATTRIBUTE, objects.named<Category>(Category.VERIFICATION))
  attribute(VerificationType.VERIFICATION_TYPE_ATTRIBUTE, objects.named<VerificationType>(FIXTURE_TYPE))
}

interface MemoryFootprintFixtureExtension {
  val integrationIds: ListProperty<String>
}

class MemoryFootprintFixturePlugin : Plugin<Project> {
  override fun apply(project: Project) {
    project.pluginManager.apply(JavaPlugin::class.java)
    val footprint = project.extensions.getByType<SourceSetContainer>().create("memoryFootprint")
    val fixture = project.extensions.create<MemoryFootprintFixtureExtension>("memoryFootprintFixture")
    val integrations = fixture.integrationIds.map { ids ->
      require(ids.isNotEmpty() && ids.all { it.isNotBlank() && ',' !in it }) {
        "Set memoryFootprintFixture.integrationIds to the agent control IDs covered by the fixture"
      }
      ids.joinToString(",")
    }
    val dependencies = project.configurations.named(footprint.compileClasspathConfigurationName)
      .flatMap { it.incoming.resolutionResult.rootComponent }
      .map { root ->
        root.dependencies.filterIsInstance<ResolvedDependencyResult>()
          .filterNot { it.isConstraint }
          .mapNotNull { it.selected.id as? ModuleComponentIdentifier }
          .joinToString(",") { "${it.group}:${it.module}:${it.version}" }
          .takeIf { it.isNotEmpty() }
      }
    val fixtureJar = project.tasks.register<Jar>("memoryFootprintFixtureJar") {
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      description = "Package the application code used to measure this instrumentation"
      archiveClassifier.set(FIXTURE_TYPE)
      manifest.attributes(
        mapOf(
          "Footprint-Module" to project.path,
          "Footprint-Integrations" to integrations,
          "Footprint-Dependencies" to dependencies,
        ),
      )
      from(footprint.output)
    }
    project.configurations.consumable("memoryFootprintFixture") {
      attributes.footprintFixtureAttributes(project.objects)
      outgoing.artifact(fixtureJar)
    }
  }
}
