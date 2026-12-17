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

/**
 * Resolves the active local Unix socket on demand, once across all test projects.
 * Native Windows named-pipe discovery stays with Testcontainers.
 */
abstract class DockerContext @Inject constructor(
  private val execOperations: ExecOperations,
) : BuildService<DockerContext.Parameters> {
  interface Parameters : BuildServiceParameters {
    val executable: Property<String>
  }

  private val endpoint: URI? by lazy {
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
        val uri = URI(output.toString(Charsets.UTF_8).trim())
        uri.takeIf { it.scheme == "unix" && it.path?.startsWith("/") == true && it.path != DEFAULT_SOCKET }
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
    test.environment("DOCKER_HOST", host.toString())
    val osName = System.getProperty("os.name")
    // Docker Desktop for Linux publishes `~/.docker/desktop/docker.sock` in its desktop-linux context.
    // But setting `DOCKER_HOST` makes Testcontainers use its environment strategy, which bypasses
    // the `DockerDesktopClientProviderStrategy` that maps to `/var/run/docker.sock` inside the VM.
    // So it's required to restore that mapping for Ryuk when the discovered endpoint is Docker Desktop's
    // socket.
    // Other Linux daemons, including rootless Docker, use their own socket for the mount.
    val usesVmSocket = osName.startsWith("Mac") ||
      (osName == "Linux" && host.path == File(userHome, LINUX_DOCKER_DESKTOP_SOCKET).path)
    if (usesVmSocket &&
      test.environment["TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE"]?.toString().isNullOrBlank()
    ) {
      test.environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", DEFAULT_SOCKET)
    }
  }

  private companion object {
    const val DEFAULT_SOCKET = "/var/run/docker.sock"
    const val LINUX_DOCKER_DESKTOP_SOCKET = ".docker/desktop/docker.sock"
  }
}
