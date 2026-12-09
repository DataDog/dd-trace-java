package datadog.buildlogic.tagRegistry

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.intellij.lang.annotations.Language
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/**
 * A ref is for a one-off borrowing. A ref to a tag the span type already carries fails generation;
 * refs that stand in for a parent or a mixin are reported as warnings.
 */
class TagRegistryRefChecksTest {
  @TempDir
  lateinit var directory: File

  private val conventions =
    """
    span_types:
      base:
        abstract: true
        tags:
          - { dd-name: component, type: string }
      http:
        abstract: true
        extends: base
        tags:
          - { dd-name: http.method, type: string, required: required }
      http.server:
        extends: http
        tags:
          - { dd-name: http.route, type: string }
      http.client:
        extends: http
      db.client:
        extends: base
        tags:
          - { dd-name: db.instance, type: string }
      db.sql:
        extends: db.client
      db.redis:
        extends: db.client
    mixins:
      peer:
        applies: [ http.client, db.client ]
        tags:
          - { dd-name: peer.service, type: string }
    """

  @Test
  fun `a ref to a tag the type already carries from its parent fails`() {
    val withRef = withTags("db.sql", "- { ref: db.instance }")

    assertThatIllegalArgumentException()
      .isThrownBy { parse(withRef) }
      .withMessageContaining("span type 'db.sql' refs 'db.instance'")
      .withMessageContaining("drop the ref")
  }

  @Test
  fun `a ref to a tag the type already carries from a mixin fails`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(withTags("http.client", "- { ref: peer.service }")) }
      .withMessageContaining("span type 'http.client' refs 'peer.service'")
  }

  @Test
  fun `a ref that changes the requirement level is kept`() {
    parse(withTags("db.sql", "- { ref: db.instance, required: required }"))
  }

  @Test
  fun `a mixin ref that every type it reaches already carries fails`() {
    val withMixin = conventions.trimIndent() + mixin("extra", "[ db.sql, db.redis ]", "- { ref: db.instance }")

    assertThatIllegalArgumentException()
      .isThrownBy { parse(withMixin) }
      .withMessageContaining("mixin 'extra' refs 'db.instance'")
  }

  @Test
  fun `a mixin ref that some type it reaches needs is kept`() {
    parse(conventions.trimIndent() + mixin("extra", "[ db.sql, http.server ]", "- { ref: db.instance }"))
  }

  @Test
  fun `a tag two types borrow from outside its scope is a warning`() {
    val findings =
      findings(addTags(withTags("db.sql", "- { ref: http.route }"), "db.redis", "- { ref: http.route }"))

    assertThat(findings.filter { it.error }).isEmpty()
    assertThat(findings.map { it.message })
      .anyMatch { it.startsWith("'http.route' is ref'd by db.redis, db.sql") && it.contains("a mixin or a common parent") }
  }

  @Test
  fun `a ref to a tag on an unrelated branch is a warning`() {
    val findings = findings(withTags("db.sql", "- { ref: http.method }"))

    assertThat(findings.filter { it.error }).isEmpty()
    assertThat(findings.map { it.message })
      .containsExactly("span type 'db.sql' refs 'http.method', declared on 'http', an unrelated branch of the span types")
  }

  @Test
  fun `a ref within its declaring type's subtree is no warning`() {
    val nested =
      conventions.replace("  http.client:\n        extends: http\n", "  http.client:\n        extends: http\n      http.client.retry:\n        extends: http.client\n")

    assertThat(findings(addTags(nested, "http.client.retry", "- { ref: http.method, required: optional }"))).isEmpty()
  }

  @Test
  fun `concept refs are exempt from the warnings`() {
    val withConcept =
      "concepts:\n  - { concept: peer.server.port, type: int, dd-name: peer.port, otel-name: server.port }\n" +
        addTags(withTags("db.sql", "- { concept-ref: peer.server.port }"), "http.client", "- { concept-ref: peer.server.port }")

    assertThat(findings(withConcept)).isEmpty()
  }

  @Test
  fun `an overlay can't make the shared file's refs redundant`() {
    val root = withTags("db.sql", "- { ref: http.route, required: recommended }")
    val overlay = "mixins:\n  tracer_route:\n    applies: [ db.sql ]\n    tags:\n      - { ref: http.route }\n"

    // The shared ref is judged on the shared file alone. The overlay's mixin ref is the redundant one.
    assertThat(TagConventions.refFindingsOf(readYaml(root), readYaml(overlay)).filter { it.error }.map { it.message })
      .containsExactly("mixin 'tracer_route' refs 'http.route', which every span type it reaches already carries; drop the ref")
  }

  @Test
  fun `warnings are in the assignment report`() {
    val output = File(directory, "generated")

    TagRegistryGenerator.generate(directory.conventionsFile(withTags("db.sql", "- { ref: http.method }")), output)

    val report = File(output, "tag-assignment.txt").readText().substringAfter("# REF CHECKS")
    assertThat(report).contains("warnings=1")
    assertThat(report).contains("span type 'db.sql' refs 'http.method'")
  }

  @Test
  fun `the shared conventions and the Java overlay parse, so they have no redundant refs`() {
    TagConventions.parse(readRepoYaml("tag-conventions.yaml"), readRepoYaml("tag-conventions-java.yaml"))
  }

  /** Only Java's overlay is a generator input, so for the others only their refs are checked. */
  @ParameterizedTest
  @ValueSource(strings = ["java", "dotnet", "go", "nodejs", "php", "python", "ruby"])
  fun `no tracer overlay has redundant refs`(tracer: String) {
    val findings = TagConventions.refFindingsOf(readRepoYaml("tag-conventions.yaml"), readRepoYaml("tag-conventions-$tracer.yaml"))

    assertThat(findings.filter { it.error }.map { it.message }).isEmpty()
  }

  /** Adds tag entries to [type] in [yaml], creating its `tags:` list when it has none. */
  private fun withTags(type: String, vararg entries: String) = addTags(conventions, type, *entries)

  private fun addTags(yaml: String, type: String, vararg entries: String): String {
    val lines = yaml.trimIndent().lines().toMutableList()
    val at = lines.indexOfFirst { it == "  $type:" }
    require(at >= 0) { "no span type $type" }
    var end = at + 1
    while (end < lines.size && lines[end].startsWith("    ")) end++
    val tagsAt = (at + 1 until end).firstOrNull { lines[it] == "    tags:" }
    val added = entries.map { "      $it" }
    if (tagsAt == null) lines.addAll(end, listOf("    tags:") + added) else lines.addAll(end, added)
    return lines.joinToString("\n")
  }

  private fun mixin(name: String, applies: String, entry: String) = "\n  $name:\n    applies: $applies\n    tags:\n      $entry\n"

  private fun findings(@Language("yaml") root: String) = parse(root).refFindings()

  private fun parse(@Language("yaml") root: String) = TagConventions.parse(readYaml(root), emptyMap())
}
