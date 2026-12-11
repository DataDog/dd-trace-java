package datadog.buildlogic.footprint

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

abstract class MemoryFootprintTask : DefaultTask() {
  @get:Inject
  protected abstract val execOperations: ExecOperations

  @get:Internal
  abstract val workingDirectory: DirectoryProperty

  @get:Nested
  abstract val javaLauncher: Property<JavaLauncher>

  @get:Classpath
  abstract val runnerClasspath: ConfigurableFileCollection

  protected fun runFootprint(
    arguments: List<String>,
    variables: Map<String, String> = emptyMap(),
    main: String = "datadog.footprint.Footprint",
  ) {
    execOperations.javaexec {
      workingDir = this@MemoryFootprintTask.workingDirectory.get().asFile
      executable(javaLauncher.get().executablePath.asFile)
      classpath(runnerClasspath)
      mainClass.set(main)
      args(arguments)
      environment(variables)
    }
  }
}

@UntrackedTask(because = "Measurements depend on this JVM and machine. The capture manifest controls resume.")
abstract class CaptureMemoryFootprintTask : MemoryFootprintTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val agentJar: RegularFileProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val configuration: RegularFileProperty

  @get:Classpath
  abstract val fixtures: ConfigurableFileCollection

  @get:OutputDirectory
  @get:Optional
  abstract val runDirectory: DirectoryProperty

  @get:Internal
  abstract val defaultRunDirectory: DirectoryProperty

  @TaskAction
  fun capture() {
    val config = configuration.get().asFile.absolutePath
    val variables = mutableMapOf(
      "FOOTPRINT_AGENT_JAR" to agentJar.get().asFile.absolutePath,
      "FOOTPRINT_FIXTURE_JARS" to fixtures.asPath,
    )
    val arguments = if (runDirectory.isPresent) {
      check(!fixtures.isEmpty) { "A reference capture requires module fixtures" }
      listOf("capture-reference", config, runDirectory.get().asFile.absolutePath)
    } else {
      variables["FOOTPRINT_RUN_DIRECTORY"] = defaultRunDirectory.get().asFile.absolutePath
      listOf("capture", config)
    }
    runFootprint(arguments, variables)
  }
}

@DisableCachingByDefault(because = "Catalogue assembly reads the local capture JDK and its packaged agent.")
abstract class AssembleMemoryFootprintTask : MemoryFootprintTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val agentJar: RegularFileProperty

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  abstract val reference: DirectoryProperty

  @get:OutputFile
  abstract val catalogue: RegularFileProperty

  @TaskAction
  fun assemble() {
    runFootprint(
      listOf(
        "assemble",
        agentJar.get().asFile.absolutePath,
        catalogue.get().asFile.absolutePath,
        reference.get().asFile.absolutePath,
      ),
    )
  }
}

@UntrackedTask(because = "The runner locks the capture directory and manages its reports.")
abstract class MemoryFootprintRunTask : MemoryFootprintTask() {
  enum class Operation {
    RESUME,
    COMPILE,
    ANALYSE,
  }

  @get:Input
  abstract val operation: Property<Operation>

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  abstract val runDirectory: DirectoryProperty

  @TaskAction
  fun updateRun() {
    val run = runDirectory.get().asFile.absolutePath
    when (operation.get()) {
      Operation.RESUME -> runFootprint(listOf("resume", run))
      Operation.COMPILE -> runFootprint(listOf("catalogue", run))
      Operation.ANALYSE -> runFootprint(listOf(run), main = "datadog.footprint.FootprintHeap")
    }
  }
}

@DisableCachingByDefault(because = "Copies the calculator assets and its catalogue.")
abstract class PrepareMemoryFootprintSiteTask : DefaultTask() {
  @get:Inject
  protected abstract val fileSystemOperations: FileSystemOperations

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val catalogue: RegularFileProperty

  @get:Input
  val siteAssets: Map<String, String>
    get() = listOf("index.html", "calculator.css", "calculator.js", "model.js").associateWith { name ->
      checkNotNull(PrepareMemoryFootprintSiteTask::class.java.getResource("site/$name")).readText()
    }

  @get:OutputDirectory
  abstract val siteDirectory: DirectoryProperty

  @TaskAction
  fun prepare() {
    val assets = siteAssets
    val staging = temporaryDir
    assets.forEach { (name, contents) -> staging.resolve(name).writeText(contents) }
    fileSystemOperations.sync {
      from(staging) { include(assets.keys) }
      from(catalogue) { rename { "catalogue.json" } }
      into(siteDirectory.get())
    }
  }
}

@DisableCachingByDefault(because = "Serves a local directory until the build is cancelled.")
abstract class ServeMemoryFootprintSiteTask : DefaultTask() {
  @get:Inject
  protected abstract val execOperations: ExecOperations

  @get:Nested
  abstract val javaLauncher: Property<JavaLauncher>

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val siteDirectory: DirectoryProperty

  @get:Input
  abstract val port: Property<Int>

  @TaskAction
  fun serve() {
    execOperations.exec {
      executable(javaLauncher.get().executablePath.asFile)
      args(
        "-m",
        "jdk.httpserver",
        "-b",
        "127.0.0.1",
        "-p",
        port.get().toString(),
        "-d",
        siteDirectory.get().asFile.absolutePath,
      )
    }
  }
}
