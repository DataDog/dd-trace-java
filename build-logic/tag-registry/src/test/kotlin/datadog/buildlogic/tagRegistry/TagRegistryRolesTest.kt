package datadog.buildlogic.tagRegistry

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.intellij.lang.annotations.Language
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `role` and `propagated` are recorded on tags and reported, without changing generated code. */
class TagRegistryRolesTest {
  @TempDir
  lateinit var directory: File

  private val conventions =
    """
    trace_level:
      tags:
        - { dd-name: language, type: string }
        - { dd-name: _dd.p.dm, type: string, propagated: true }
    span_types:
      base:
        abstract: true
        tags:
          - { dd-name: service, type: string, role: field }
          - { dd-name: component, type: string }
    mixins:
      special_keys:
        tags:
          - { dd-name: resource.name, type: string, role: field }
          - { dd-name: manual.keep, type: boolean, role: directive }
    """

  @Test
  fun `role defaults to tag and propagated to false`() {
    val tags = TagRegistry.build(parse(conventions)).tags.associateBy { it.ddName }

    assertThat(tags.getValue("component").role).isEqualTo(TagConventions.Role.TAG)
    assertThat(tags.getValue("component").propagated).isFalse()
    assertThat(tags.getValue("language").propagated).isFalse()
  }

  @Test
  fun `role and propagated are recorded`() {
    val tags = TagRegistry.build(parse(conventions)).tags.associateBy { it.ddName }

    assertThat(tags.getValue("service").role).isEqualTo(TagConventions.Role.FIELD)
    assertThat(tags.getValue("resource.name").role).isEqualTo(TagConventions.Role.FIELD)
    assertThat(tags.getValue("manual.keep").role).isEqualTo(TagConventions.Role.DIRECTIVE)
    assertThat(tags.getValue("_dd.p.dm").propagated).isTrue()
  }

  @Test
  fun `the assignment report lists roles and propagated tags`() {
    val output = File(directory, "generated")

    TagRegistryGenerator.generate(directory.conventionsFile(conventions), output)

    val section =
      File(output, "tag-assignment.txt").readText().substringAfter("# ROLES AND PROPAGATION")
        .lines().map { it.trim().replace(Regex("\\s+"), " ") }
    assertThat(section).contains(
      "service field - -",
      "resource.name field - -",
      "manual.keep directive - -",
      "_dd.p.dm tag yes -",
    )
    assertThat(section).noneMatch { it.startsWith("component ") || it.startsWith("language ") }
  }

  @Test
  fun `neither field changes the generated code`() {
    val plain = File(directory, "plain")
    val annotated = File(directory, "annotated")
    val stripped =
      conventions
        .replace(", role: field", "")
        .replace(", role: directive", "")
        .replace(", propagated: true", "")

    TagRegistryGenerator.generate(directory.writeFile("plain.yaml", stripped), plain)
    TagRegistryGenerator.generate(directory.conventionsFile(conventions), annotated)

    assertThat(knownTags(annotated)).isEqualTo(knownTags(plain))
  }

  @Test
  fun `an unknown role fails`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(conventions.replace("role: directive", "role: instruction")) }
      .withMessageContaining("manual.keep")
      .withMessageContaining("instruction")
  }

  @Test
  fun `propagated must be a boolean`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(conventions.replace("propagated: true", "propagated: yes-please")) }
      .withMessageContaining("_dd.p.dm")
  }

  @Test
  fun `only trace-level tags can be propagated`() {
    val onSpan = conventions.replace("{ dd-name: component, type: string }", "{ dd-name: component, type: string, propagated: true }")
    val inMixin = conventions.replace("{ dd-name: resource.name, type: string, role: field }", "{ dd-name: resource.name, type: string, propagated: true }")

    assertThatIllegalArgumentException().isThrownBy { parse(onSpan) }
      .withMessageContaining("component").withMessageContaining("trace_level")
    assertThatIllegalArgumentException().isThrownBy { parse(inMixin) }
      .withMessageContaining("resource.name").withMessageContaining("trace_level")
  }

  @Test
  fun `propagated false is allowed anywhere`() {
    parse(conventions.replace("{ dd-name: component, type: string }", "{ dd-name: component, type: string, propagated: false }"))
  }

  private fun knownTags(output: File) = File(output, "java/datadog/trace/api/KnownTags.java").readText()

  private fun parse(@Language("yaml") root: String) = TagConventions.parse(readYaml(root), emptyMap())
}
