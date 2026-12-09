package datadog.buildlogic.tagRegistry

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.intellij.lang.annotations.Language
import java.io.File

internal fun File.writeFile(path: String, vararg contents: String) = resolve(path).apply {
  parentFile.mkdirs()
  writeText(contents.joinToString("\n") { it.trimIndent() } + "\n")
}

internal fun File.conventionsFile(@Language("yaml") yamlText: String) = writeFile("tag-conventions.yaml", yamlText)

/** Reads a YAML mapping, as the generator would read a conventions file; blank text is empty. */
internal fun readYaml(yaml: String): Map<String, Any?> = if (yaml.isBlank()) {
  emptyMap()
} else {
  ObjectMapper(YAMLFactory()).readValue(yaml.trimIndent(), object : TypeReference<Map<String, Any?>>() {})
}
