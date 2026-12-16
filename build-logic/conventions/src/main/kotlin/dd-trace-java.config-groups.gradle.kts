import datadog.buildlogic.config.ConfigGroupsExtension
import datadog.buildlogic.config.DeclarationsArgument

// Generates the config groups of a module: adds the config group processor of build-logic to
// the annotation processor path, and passes it the declaration file. The root build substitutes
// the build-logic project for these coordinates through its top-level includeBuild.
val processor = "datadog.buildlogic:config-processor"

val configGroups = extensions.create<ConfigGroupsExtension>("configGroups")
configGroups.declarations.convention(layout.settingsDirectory.file("metadata/supported-configurations.json"))

pluginManager.withPlugin("java") {
  val sourceSets = the<SourceSetContainer>()
  configGroups.sourceSetNames.add(SourceSet.MAIN_SOURCE_SET_NAME)
  configGroups.sourceSetNames.all {
    sourceSets.named(this) {
      dependencies.add(annotationProcessorConfigurationName, processor)
      // Generated classes are annotated with datadog.trace.api.internal.Generated
      dependencies.add(compileOnlyConfigurationName, project(":components:annotations"))
      tasks.named<JavaCompile>(compileJavaTaskName) {
        options.compilerArgumentProviders.add(DeclarationsArgument(configGroups.declarations))
      }
    }
  }
}

// TODO(CFG-8) Check the generated groups: a test task that creates every group of a module from
//  runtime and build-time configs, and build-wide checks over the groups of all modules, such as
//  one lifecycle per key across modules and a declared toggle for each integration. They need the
//  processor to list the groups it generates, which it no longer does.
