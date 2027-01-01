package datadog.gradle.plugin.muzzle

import com.fasterxml.jackson.databind.ObjectMapper
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters

interface SupportedVersionsScanParameters : WorkParameters {
  val instrumentationClassPath: ConfigurableFileCollection

  /** The muzzle directive names to scan, as muzzle validation names them: the module for an unnamed directive. */
  val directiveNames: ListProperty<String>

  /** Receives, for each directive, its instrumentation names to whether they are enabled by default. */
  val resultFile: RegularFileProperty
}

/**
 * Lists the instrumentations each muzzle directive validates. It runs in a worker process without the runner's
 * `DD_*` and `OTEL_*` configuration, so enabled-by-default reflects the instrumentations, not the runner.
 */
abstract class SupportedVersionsScanAction : WorkAction<SupportedVersionsScanParameters> {
  override fun execute() {
    val result = (MuzzleAction.createClassLoader(parameters.instrumentationClassPath) as java.net.URLClassLoader).use { cl ->
      val scanPlugin = cl.loadClass("datadog.trace.agent.tooling.muzzle.MuzzleVersionScanPlugin")
      val listMethod = scanPlugin.getMethod("listInstrumentationsEnabled", ClassLoader::class.java, String::class.java)
      parameters.directiveNames.get().map { name -> listMethod.invoke(null, cl, name.ifEmpty { null }) }
    }
    ObjectMapper().writeValue(parameters.resultFile.get().asFile, result)
  }
}
