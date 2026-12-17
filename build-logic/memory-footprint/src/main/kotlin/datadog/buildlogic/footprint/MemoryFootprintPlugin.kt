package datadog.buildlogic.footprint

import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ResolvableConfiguration
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.plugins.JavaBasePlugin
import org.gradle.api.provider.Property
import org.gradle.api.tasks.bundling.Zip
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.gradle.language.base.plugins.LifecycleBasePlugin

interface MemoryFootprintExtension {
  val agentJar: RegularFileProperty
  val javaLauncher: Property<JavaLauncher>
}

class MemoryFootprintPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    project.pluginManager.apply(JavaBasePlugin::class.java)
    val footprint = project.extensions.create<MemoryFootprintExtension>("memoryFootprint")
    val toolchains = project.extensions.getByType<JavaToolchainService>()
    footprint.javaLauncher.convention(
      toolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(17))
      },
    )

    val runner = project.runtimeJars("memoryFootprintRunner")
    val heapAnalyzer = project.runtimeJars("memoryFootprintHeapAnalyzer")
    val runnerModule = "com.datadoghq:memory-footprint-runner"
    project.dependencies.add("memoryFootprintRunner", runnerModule)
    val analyserDependency = project.dependencies.create(runnerModule) as ExternalModuleDependency
    analyserDependency.capabilities { requireFeature("heap-analysis") }
    project.dependencies.add("memoryFootprintHeapAnalyzer", analyserDependency)

    val fixtureGraph = project.runtimeJars("memoryFootprintFixtures")
    val fixtureJars = fixtureGraph.map { configuration ->
      configuration.incoming.artifactView {
        // The Java graph supplies the modules that ship in the aggregate instrumentation JAR.
        withVariantReselection()
        componentFilter { it is ProjectComponentIdentifier }
        attributes.footprintFixtureAttributes(project.objects)
      }.files
    }
    val root = project.isolated.rootProject.projectDirectory
    val profiles = root.dir("build-logic/memory-footprint/runner/profiles")
    val properties = project.providers
    val runs = project.layout.buildDirectory.dir("memory-footprint/runs")
    val run = root.dir(properties.gradleProperty("memoryFootprintRunDirectory"))
      .orElse(runs.map { it.dir("reference") })
    val idleRun = runs.map { it.dir("idle-diagnostic") }
    val tasks = project.tasks
    tasks.withType<MemoryFootprintTask>().configureEach {
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      workingDirectory.set(root)
      javaLauncher.set(footprint.javaLauncher)
    }
    tasks.withType<CaptureMemoryFootprintTask>().configureEach {
      runnerClasspath.from(runner)
      agentJar.set(footprint.agentJar)
    }
    val diagnostic = tasks.register<CaptureMemoryFootprintTask>("captureMemoryFootprint") {
      description = "Capture the assembled Java agent memory footprint with a diagnostic fixture"
      defaultRunDirectory.set(idleRun)
      configuration.set(
        root.file(properties.gradleProperty("memoryFootprintConfig")).orElse(profiles.file("idle-ownership.json")),
      )
    }
    val capture = tasks.register<CaptureMemoryFootprintTask>("captureMemoryFootprintReference") {
      description = "Capture or resume the shared memory footprint reference with module fixtures"
      configuration.set(
        root.file(properties.gradleProperty("memoryFootprintReferenceConfig")).orElse(profiles.file("joint.json")),
      )
      fixtures.from(fixtureJars)
      runDirectory.set(run)
    }
    val reportDirectory = project.layout.buildDirectory.dir("reports/memory-footprint")
    val assemble = tasks.register<AssembleMemoryFootprintTask>("assembleMemoryFootprintCatalogue") {
      description = "Assemble one instrumentation catalogue from the packaged agent and captured measurements"
      runnerClasspath.from(runner)
      agentJar.set(footprint.agentJar)
      val imported = root.dir(properties.gradleProperty("memoryFootprintReferenceRun"))
      // Imported captures must not add the capture task to the task graph.
      reference.set(if (imported.isPresent) imported else capture.flatMap { it.runDirectory })
      catalogue.set(reportDirectory.map { it.file("catalogue.json") })
    }
    val prepareSite = tasks.register<PrepareMemoryFootprintSiteTask>("prepareMemoryFootprintSite") {
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      description = "Prepare the memory footprint calculator and its catalogue"
      catalogue.set(assemble.flatMap { it.catalogue })
      siteDirectory.set(reportDirectory.map { it.dir("site") })
    }
    tasks.register<ServeMemoryFootprintSiteTask>("serveMemoryFootprint") {
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      description = "Serve the memory footprint calculator locally until the build is cancelled"
      javaLauncher.set(toolchains.launcherFor {})
      siteDirectory.set(prepareSite.flatMap { it.siteDirectory })
      port.set(properties.gradleProperty("memoryFootprintPort").map(String::toInt).orElse(8080))
    }
    tasks.register<Zip>("archiveMemoryFootprintSite") {
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      description = "Archive the memory footprint calculator and its catalogue for deployment"
      from(prepareSite.flatMap { it.siteDirectory })
      destinationDirectory.set(reportDirectory)
      archiveFileName.set("memory-footprint-site.zip")
    }
    tasks.register<MemoryFootprintRunTask>("resumeMemoryFootprintReference") {
      description = "Resume measurements with the artifacts and JVM saved in a capture directory"
      runnerClasspath.from(runner)
      operation.set(MemoryFootprintRunTask.Operation.RESUME)
      runDirectory.set(run)
    }
    tasks.register<MemoryFootprintRunTask>("compileMemoryFootprintReference") {
      description = "Fit the reference model again from the measurements in a capture directory"
      runnerClasspath.from(runner)
      operation.set(MemoryFootprintRunTask.Operation.COMPILE)
      runDirectory.set(run)
    }
    tasks.register<MemoryFootprintRunTask>("analyseMemoryFootprintIdleHeap") {
      description = "Attribute the heap outside the JOL object graph using paired idle HPROF dumps"
      mustRunAfter(diagnostic)
      runnerClasspath.from(heapAnalyzer)
      operation.set(MemoryFootprintRunTask.Operation.ANALYSE)
      runDirectory.set(
        root.dir(properties.gradleProperty("memoryFootprintIdleRun")).orElse(idleRun),
      )
    }
  }

  private fun Project.runtimeJars(name: String): NamedDomainObjectProvider<ResolvableConfiguration> {
    val dependencies = configurations.dependencyScope(name)
    return configurations.resolvable("${name}Jars") {
      extendsFrom(dependencies.get())
      attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named<Usage>(Usage.JAVA_RUNTIME))
      attributes.attribute(
        LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
        objects.named<LibraryElements>(LibraryElements.JAR),
      )
    }
  }
}
