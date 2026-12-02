package datadog.buildlogic.testcontainers

import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.testing.Test
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.util.Properties
import javax.inject.Inject

/** Resolves the build's Docker context on demand, once across all test projects. */
abstract class DockerContext @Inject constructor(
  private val execOperations: ExecOperations,
) : BuildService<DockerContext.Parameters> {
  interface Parameters : BuildServiceParameters {
    val executable: Property<String>
  }

  private val endpoint: String? by lazy {
    val output = ByteArrayOutputStream()

    val result = try {
      execOperations.exec {
        commandLine(parameters.executable.get(), "context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
        standardOutput = output
        errorOutput = OutputStream.nullOutputStream()
        isIgnoreExitValue = true
      }
    } catch (_: GradleException) {
      null
    }

    when {
      result?.exitValue != 0 -> null

      else -> runCatching {
        val host = output.toString(Charsets.UTF_8).trim()
        val uri = URI(host)
        host.takeIf { uri.scheme == "unix" && uri.path?.startsWith("/") == true && uri.path != DEFAULT_SOCKET }
      }.getOrNull()
    }
  }

  fun configure(test: Test) {
    // Don't change external DOCKER_HOST if already set
    if (!test.environment["DOCKER_HOST"]?.toString().isNullOrBlank()) {
      return
    }

    val configuration = Properties()
    val userHome = test.systemProperties["user.home"]?.toString() ?: System.getProperty("user.home")
    val configFile = File(userHome, ".testcontainers.properties")
    if (configFile.isFile) {
      configFile.inputStream().use { configuration.load(it) }
    }
    if (configuration.containsKey("tc.host") || configuration.containsKey("docker.host")) {
      return
    }

    val host = endpoint ?: return
    test.environment("DOCKER_HOST", host)
    if (System.getProperty("os.name").startsWith("Mac") &&
      test.environment["TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE"]?.toString().isNullOrBlank()
    ) {
      // Ryuk mounts the daemon's socket from inside the Docker VM.
      test.environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", DEFAULT_SOCKET)
    }
  }

  private companion object {
    const val DEFAULT_SOCKET = "/var/run/docker.sock"
  }
}
