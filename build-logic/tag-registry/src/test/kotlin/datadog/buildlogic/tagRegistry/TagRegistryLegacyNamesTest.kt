package datadog.buildlogic.tagRegistry

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.intellij.lang.annotations.Language
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** A tracer overlay's `legacy_names:` keeps that tracer's Datadog names over the canonical ones. */
class TagRegistryLegacyNamesTest {
  @TempDir
  lateinit var directory: File

  /** Shared conventions under canonical names, shaped like tag-conventions.yaml's. */
  private val canonical =
    """
    concepts:
      - { concept: server.port,      type: int, dd-name: server.port,              otel-name: server.port }
      - { concept: network.destination.port, type: int, dd-name: network.destination.port, otel-name: server.port }
      - { concept: client.port, type: int, dd-name: client.port,      otel-name: client.port }
    span_types:
      base:
        abstract: true
        tags: [{dd-name: error.msg}]
      http.client: {extends: base, span-kind: client, include: [outbound_peer]}
      http.server: {extends: base, span-kind: server, include: [inbound_peer], tags: [{concept-ref: server.port}]}
      messaging.consumer:
        extends: base
        span-kind: consumer
        tags: [{concept-ref: network.destination.port}, {dd-name: kafka.partition, type: int}]
      messaging.producer: {extends: base, span-kind: producer, tags: [{ref: kafka.partition}]}
    mixins:
      outbound_peer:
        span-kind: client
        tags:
          - {concept-ref: network.destination.port}
          - {dd-name: network.destination.name, otel-name: server.address}
      inbound_peer: {span-kind: server, tags: [{concept-ref: client.port}]}
    """

  /** The same conventions as a tracer that spells them its own way would have declared them. */
  private val legacySpelled =
    canonical
      .replace("dd-name: network.destination.port", "dd-name: peer.port")
      .replace("dd-name: client.port", "dd-name: peer.port")
      .replace("error.msg", "error.message")
      .replace("kafka.partition", "partition")
      .replace("network.destination.name", "peer.hostname")

  private val legacyNames =
    """
    legacy_names:
      network.destination.port: peer.port
      client.port: peer.port
      network.destination.name: peer.hostname
      error.msg: error.message
      kafka.partition: partition
    """

  @Test
  fun `legacy names generate exactly what the tracer's own spellings would`() {
    val withLegacyNames = File(directory, "legacy")
    val spelledOut = File(directory, "spelled")
    val conventions = directory.conventionsFile(canonical)

    TagRegistryGenerator.generate(conventions, withLegacyNames, directory.writeFile("overlay.yaml", legacyNames))
    TagRegistryGenerator.generate(directory.writeFile("spelled.yaml", legacySpelled), spelledOut)

    assertThat(knownTags(withLegacyNames)).isEqualTo(knownTags(spelledOut))
  }

  @Test
  fun `canonical spellings are not resolved by name`() {
    val output = File(directory, "generated")

    TagRegistryGenerator.generate(
      directory.conventionsFile(canonical),
      output,
      directory.writeFile("overlay.yaml", legacyNames),
    )

    val source = knownTags(output)
    assertThat(source).contains("\"peer.hostname\"", "\"partition\"", "\"error.message\"")
    assertThat(source).doesNotContain(
      "\"network.destination.name\"",
      "\"kafka.partition\"",
      "\"error.msg\"",
      "\"network.destination.port\"",
    )
    // The remote client's canonical name is its OpenTelemetry name, so it appears as the OTel
    // name. Its Datadog name is still the legacy one.
    assertThat(source)
      .contains("CLIENT_PORT_NAME = \"peer.port\"")
      .doesNotContain("CLIENT_PORT_NAME = \"client.port\"")
  }

  @Test
  fun `the assignment report lists each canonical name and the name emitted for it`() {
    val output = File(directory, "generated")

    TagRegistryGenerator.generate(
      directory.conventionsFile(canonical),
      output,
      directory.writeFile("overlay.yaml", legacyNames),
    )

    val report = File(output, "tag-assignment.txt").readText()
    val legacySection = report.substringAfter("# LEGACY NAMES").lines().map { it.trim().replace(Regex("\\s+"), " ") }
    assertThat(legacySection).contains(
      "kafka.partition kafka.partition partition",
      "network.destination.name network.destination.name peer.hostname",
      "network.destination.port network.destination.port peer.port",
      "client.port client.port peer.port",
    )
    assertThat(report.substringAfter("# CONCEPTS").lines().map { it.trim().replace(Regex("\\s+"), " ") })
      .contains("network.destination.port datadog peer.port canonical network.destination.port otel server.port resolves on client, consumer")
  }

  @Test
  fun `the canonical conventions are kept, under their own names`() {
    val conv = parse(canonical, legacyNames)

    assertThat(conv.resolve("http.client").map { it.emittedName }).contains("peer.port", "peer.hostname")
    assertThat(conv.canonical!!.resolve("http.client").map { it.emittedName })
      .contains("network.destination.port", "network.destination.name")
    assertThat(conv.canonicalNames).containsEntry("partition", "kafka.partition")
      .containsEntry("network.destination.port", "network.destination.port")
  }

  @Test
  fun `intercepted and java_names use the tracer's names`() {
    val output = File(directory, "generated")
    val overlay = legacyNames.trimIndent() + "\nintercepted: [partition]\njava_names: {partition: KAFKA_PARTITION}\n"

    TagRegistryGenerator.generate(directory.conventionsFile(canonical), output, directory.writeFile("overlay.yaml", overlay))

    assertThat(knownTags(output)).contains("KAFKA_PARTITION_NAME = \"partition\"")
    val partition = TagRegistry.build(parse(canonical, overlay)).tags.single { it.ddName == "partition" }
    assertThat(partition.intercepted).isTrue()
  }

  @Test
  fun `a legacy name must be keyed by a concept or tag`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(canonical, "legacy_names: {peer.hostname: out.host}") }
      .withMessageContaining("maps 'peer.hostname', which is neither a concept nor a tag")
  }

  @Test
  fun `a legacy name that repeats the canonical name is rejected`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(canonical, "legacy_names: {kafka.partition: kafka.partition}") }
      .withMessageContaining("which is already its Datadog name")
  }

  @Test
  fun `a legacy name may not be another tag's name`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(canonical, "legacy_names: {kafka.partition: error.msg}") }
      .withMessageContaining("Datadog name 'error.msg' would name both")
      .withMessageContaining("Only concepts may share a name")
  }

  @Test
  fun `concepts may share a legacy name on spans of different kinds`() {
    val conv = parse(canonical, "legacy_names: {network.destination.port: server.port}")

    val byName = TagRegistry.build(conv).tags.filter { it.datadogName == "server.port" }
    assertThat(byName.map { it.ddName }).containsExactlyInAnyOrder("server.port", "network.destination.port")
  }

  @Test
  fun `concepts sharing a legacy name must be kept apart by span kind`() {
    val twoClientConcepts =
      """
      concepts:
        - { concept: a.port, type: int, dd-name: a.port, otel-name: a.otel.port }
        - { concept: b.port, type: int, dd-name: b.port, otel-name: b.otel.port }
      span_types:
        http.client: {span-kind: client, tags: [{concept-ref: a.port}]}
        db.client: {span-kind: client, tags: [{concept-ref: b.port}]}
      """

    assertThatIllegalArgumentException()
      .isThrownBy {
        TagRegistryGenerator.generate(
          directory.conventionsFile(twoClientConcepts),
          File(directory, "generated"),
          directory.writeFile("overlay.yaml", "legacy_names: {a.port: x.port, b.port: x.port}"),
        )
      }
      .withMessageContaining("Datadog name 'x.port' resolves to both 'a.port' and 'b.port' on client spans")
  }

  @Test
  fun `a span type may not carry a legacy name twice`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(canonical, "legacy_names: {client.port: server.port}") }
      .withMessageContaining("span type 'http.server' would carry Datadog name 'server.port' twice under the legacy names")
  }

  @Test
  fun `a legacy name may not pass through as another tag's OpenTelemetry name`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(canonical, "legacy_names: {error.msg: server.address}") }
      .withMessageContaining("span type 'http.client' would carry OpenTelemetry name 'server.address' twice under the legacy names")
  }

  @Test
  fun `a span type may not carry a canonical name twice`() {
    val clash =
      """
      span_types:
        http.client:
          span-kind: client
          tags: [{dd-name: url.full}, {dd-name: http.url, otel-name: url.full}]
      """

    assertThatIllegalArgumentException()
      .isThrownBy { parse(clash) }
      .withMessageContaining("span type 'http.client' would carry OpenTelemetry name 'url.full' twice under the canonical names")
  }

  @Test
  fun `a rename scoped to the other direction doesn't count toward a span type's names`() {
    val crossDirection =
      """
      span_types:
        http.server: {span-kind: server, tags: [{dd-name: http.hostname, otel-name: server.address}]}
        http.client:
          span-kind: client
          tags: [{dd-name: peer.hostname, otel-name: server.address}, {ref: http.hostname}]
      """

    // on client spans http.hostname keeps its own name; its inbound rename doesn't apply
    parse(crossDirection)
  }

  @Test
  fun `legacy_names must be a mapping of names`() {
    assertThatIllegalArgumentException()
      .isThrownBy { parse(canonical, "legacy_names: [peer.port]") }
      .withMessageContaining("legacy_names must be a mapping")
  }

  private fun knownTags(output: File) = File(output, "java/datadog/trace/api/KnownTags.java").readText()

  private fun parse(@Language("yaml") root: String, @Language("yaml") overlay: String = "") = TagConventions.parse(read(root), read(overlay))

  private fun read(yaml: String): Map<String, Any?> = if (yaml.isBlank()) {
    emptyMap()
  } else {
    ObjectMapper(YAMLFactory()).readValue(yaml.trimIndent(), object : TypeReference<Map<String, Any?>>() {})
  }
}
