package datadog.gradle.plugin.version

import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import javax.inject.Inject

abstract class GitCommandValueSource @Inject constructor(
  private val execOperations: ExecOperations
) : ValueSource<String, GitCommandValueSource.Parameters> {
  override fun obtain(): String {
    val workDir = parameters.workingDirectory.get()
    val commands = parameters.gitCommand.get()

    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    val result = try {
      execOperations.exec {
        commandLine(commands)
        workingDir(workDir)
        standardOutput = stdout
        errorOutput = stderr
        isIgnoreExitValue = true
      }
    } catch (e: Exception) {
      throw GradleException("Failed to run: ${commands.joinToString(" ")}", e)
    }

    val charset = Charset.defaultCharset().name()
    val output = stdout.toString(charset).trim()
    val error = stderr.toString(charset).trim()
    when {
      result.exitValue == 0 -> return output

      parameters.ignoreFailure.getOrElse(false) -> return ""

      result.exitValue == 128 &&
        (
          error.startsWith("fatal: not a git repository") ||
            error.startsWith("fatal: No names found, cannot describe anything.")
          )
      -> {
        // Behaves as if not a git repo
        return ""
      }

      else -> {
        throw GradleException(
          """
            Failed to run: ${commands.joinToString(" ")}
              (exit code: ${result.exitValue})
            Output:
            $output
            $error
          """.trimIndent()
        )
      }
    }
  }

  interface Parameters : ValueSourceParameters {
    val workingDirectory: DirectoryProperty
    val gitCommand: ListProperty<String>
    val ignoreFailure: Property<Boolean>
  }
}
