package datadog.buildlogic.config

import org.gradle.api.DomainObjectSet
import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.tasks.SourceSet
import javax.inject.Inject

/** Configures the config group annotation processor that `dd-trace-java.config-groups` adds. */
open class ConfigGroupsExtension
@Inject
constructor(
  objects: ObjectFactory,
) {
  /** The declaration file the processor checks groups against. */
  val declarations: RegularFileProperty = objects.fileProperty()

  /** The names of the source sets whose groups the processor generates; `main` by default. */
  internal val sourceSetNames: DomainObjectSet<String> = objects.domainObjectSet(String::class.java)

  /**
   * Also generates the groups of another source set, such as the test groups of a module.
   *
   * @param sourceSet the source set
   */
  fun sourceSet(sourceSet: NamedDomainObjectProvider<SourceSet>) {
    sourceSetNames.add(sourceSet.name)
  }
}
