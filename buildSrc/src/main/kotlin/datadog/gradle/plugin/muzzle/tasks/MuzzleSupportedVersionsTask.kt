package datadog.gradle.plugin.muzzle.tasks

import com.fasterxml.jackson.databind.ObjectMapper
import datadog.gradle.plugin.muzzle.MuzzleDirective
import datadog.gradle.plugin.muzzle.SupportedVersions
import datadog.gradle.plugin.muzzle.SupportedVersionsScanAction
import org.gradle.api.JavaVersion
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.workers.WorkerExecutor
import javax.inject.Inject

/** Writes this instrumentation's supported versions, see [SupportedVersions]. */
abstract class MuzzleSupportedVersionsTask : AbstractMuzzleTask() {
  @get:Input
  abstract val reportDirectives: ListProperty<MuzzleDirective>

  /** The pass directives with a range to report. */
  @get:Internal
  val reportingDirectives: Provider<List<MuzzleDirective>> = reportDirectives.map { directives ->
    directives.filter { it.assertPass && it.isReportable && it.versions != null }
  }

  @get:Classpath
  abstract val instrumentationClasspath: ConfigurableFileCollection

  /** The lockfile pinning the library versions the tests run against. */
  @get:InputFile
  @get:Optional
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val lockfile: RegularFileProperty

  /** Each test runtime classpath configuration to the Java major versions CI runs it on. */
  @get:Input
  abstract val testedRuntimes: MapProperty<String, Set<Int>>

  @get:OutputFile
  abstract val supportedVersionsFile: RegularFileProperty

  @get:Inject
  abstract val workerExecutor: WorkerExecutor

  init {
    description = "Generate this instrumentation's supported versions"
    reportDirectives.convention(emptyList())
  }

  @TaskAction
  fun generate() {
    val reporting = reportingDirectives.get()
    if (reporting.isEmpty()) {
      SupportedVersions.writeReport(supportedVersionsFile.get().asFile, SupportedVersions.ProjectReport(emptyList(), emptySet()))
      return
    }
    val scanResult = temporaryDir.resolve("instrumentations.json")
    workerExecutor.processIsolation {
      forkOptions {
        environment = System.getenv().filterKeys { !it.startsWith("DD_") && !it.startsWith("OTEL_") }
      }
    }.submit(SupportedVersionsScanAction::class.java) {
      instrumentationClassPath.from(this@MuzzleSupportedVersionsTask.instrumentationClasspath)
      // Match muzzle validation, which falls back to the module for an unnamed directive.
      directiveNames.set(reporting.map { it.name ?: it.module.orEmpty() })
      resultFile.set(scanResult)
    }
    workerExecutor.await()
    val integrations = ObjectMapper().readTree(scanResult).map { directive ->
      directive.fields().asSequence().associate { (name, enabled) -> name to enabled.asBoolean() }
    }
    val directives = reporting.zip(integrations) { directive, directiveIntegrations ->
      SupportedVersions.Directive(
        "${directive.group}:${directive.module}",
        directive.versions!!,
        directive.javaVersion?.let { JavaVersion.toVersion(it).majorVersion.toInt() },
        directiveIntegrations,
        directive.skipVersions.toSet(),
      )
    }
    val lockfile = lockfile.orNull?.asFile?.readText()?.let { SupportedVersions.parseLockfile(it) }.orEmpty()
    val fragments = SupportedVersions.fragments(directives, lockfile, testedRuntimes.get()) { logger.warn(it) }
    val report = SupportedVersions.ProjectReport(fragments, SupportedVersions.untested(directives, fragments))
    SupportedVersions.writeReport(supportedVersionsFile.get().asFile, report)
  }
}
