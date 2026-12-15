package datadog.buildlogic.tagRegistry

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.intellij.lang.annotations.Language
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * `transport` is the first tracer-produced role. A tracer's overlay says with `materialize:` whether
 * it stores such a tag (the default) or writes it only in its serializer, in which case it has no id.
 */
class TagRegistryTransportTest {
  @TempDir
  lateinit var directory: File

  private val conventions =
    """
    span_types:
      base:
        abstract: true
        tags:
          - { dd-name: component, type: string }
    mixins:
      special_keys:
        tags:
          - { dd-name: sampling.priority, type: int, role: directive }
      span_payload:
        tags:
          - { dd-name: _sampling_priority_v1, type: int, role: transport, derived-from: sampling.priority }
          - { dd-name: _dd.tags.process, type: string, role: transport }
    """

  @Test
  fun `transport is a tracer-produced role, and derived-from is recorded`() {
    val tags = TagRegistry.build(parse()).tags.associateBy { it.ddName }

    assertThat(tags.getValue("_sampling_priority_v1").role).isEqualTo(TagConventions.Role.TRANSPORT)
    assertThat(TagConventions.Role.TRANSPORT.tracerProduced).isTrue()
    assertThat(TagConventions.Role.entries.filter { it.tracerProduced }).containsExactly(TagConventions.Role.TRANSPORT)
    assertThat(tags.getValue("_sampling_priority_v1").derivedFrom).isEqualTo("sampling.priority")
  }

  @Test
  fun `a transport tag is stored, with an id, by default`() {
    val reg = TagRegistry.build(parse(overlay = "materialize:\n  _sampling_priority_v1: stored"))

    assertThat(reg.tags.map { it.ddName }).contains("_sampling_priority_v1", "_dd.tags.process")
    assertThat(reg.serializerOnly).isEmpty()
  }

  @Test
  fun `a transport tag written only in the serializer gets no id`() {
    val reg = TagRegistry.build(parse(overlay = "materialize:\n  _dd.tags.process: serializer"))

    assertThat(reg.tags.map { it.ddName }).contains("_sampling_priority_v1").doesNotContain("_dd.tags.process")
    assertThat(reg.serializerOnly).containsExactly("_dd.tags.process")
  }

  @Test
  fun `serializer-only tags are named in KnownTags and the report`() {
    val output = File(directory, "generated")
    val overlay = directory.writeFile("overlay.yaml", "materialize:\n  _dd.tags.process: serializer")

    TagRegistryGenerator.generate(directory.conventionsFile(conventions), output, overlay)

    val knownTags = File(output, "java/datadog/trace/api/KnownTags.java").readText()
    assertThat(knownTags).contains("public static final class SerializerOnly {")
    assertThat(knownTags).contains("public static final String DD_TAGS_PROCESS = \"_dd.tags.process\";")
    assertThat(knownTags).doesNotContain("public static final long DD_TAGS_PROCESS =")
    val report = File(output, "tag-assignment.txt").readText()
    assertThat(report.substringAfter("# SERIALIZER ONLY").substringBefore("# REF CHECKS")).contains("_dd.tags.process")
    assertThat(report.substringAfter("# ROLES AND PROPAGATION").lines().map { it.trim().replace(Regex("\\s+"), " ") })
      .contains("_sampling_priority_v1 transport - sampling.priority")
  }

  @Test
  fun `without serializer-only tags there is no SerializerOnly class`() {
    val output = File(directory, "generated")

    TagRegistryGenerator.generate(directory.conventionsFile(conventions), output)

    assertThat(File(output, "java/datadog/trace/api/KnownTags.java").readText()).doesNotContain("SerializerOnly")
  }

  @Test
  fun `only tracer-produced tags are materialized`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(overlay = "materialize:\n  component: serializer") }
      .withMessageContaining("'component'")
      .withMessageContaining("tracer-produced")
  }

  @Test
  fun `materialize values are stored or serializer`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(overlay = "materialize:\n  _dd.tags.process: lazily") }
      .withMessageContaining("lazily")
  }

  @Test
  fun `materialize names a declared tag`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(overlay = "materialize:\n  _dd.nope: serializer") }
      .withMessageContaining("'_dd.nope'")
  }

  @Test
  fun `a transport tag can't be intercepted`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(overlay = "intercepted:\n  - _sampling_priority_v1") }
      .withMessageContaining("_sampling_priority_v1")
      .withMessageContaining("transport")
  }

  @Test
  fun `derived-from names a declared tag`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(conventions.replace("derived-from: sampling.priority", "derived-from: sampling.prio")) }
      .withMessageContaining("sampling.prio")
  }

  private fun parse(@Language("yaml") root: String = conventions, @Language("yaml") overlay: String = "") = TagConventions.parse(readYaml(root), readYaml(overlay))
}
