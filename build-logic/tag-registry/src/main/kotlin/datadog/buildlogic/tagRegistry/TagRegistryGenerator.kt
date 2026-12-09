package datadog.buildlogic.tagRegistry

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File
import java.util.Locale

/** Emits the Java tag registry and reports in a deterministic order. */
object TagRegistryGenerator {
  /**
   * Parses the conventions YAML, plus the tracer overlay when there is one, and writes the full
   * generated tree under [outDir].
   */
  fun generate(tagConventionsFile: File, outDir: File, tracerOverlayFile: File? = null) {
    val mapper = ObjectMapper(YAMLFactory())
    fun read(file: File): Map<String, Any?> = file.inputStream().use { mapper.readValue(it, object : TypeReference<Map<String, Any?>>() {}) } ?: emptyMap()
    val domain = read(tagConventionsFile)
    val overlay = tracerOverlayFile?.let(::read) ?: emptyMap()

    // Validate before touching the destination tree: an invalid domain model must fail loudly,
    // not after the previous (valid) generated output has already been wiped out.
    // Emitting validates too (a KnownTags constant claimed by two tags fails), so everything is
    // rendered before the tree is touched as well.
    val conv = TagConventions.parse(domain, overlay)
    // The shared, canonical names must form a valid registry too, not only this tracer's.
    conv.canonical?.let { TagRegistry.build(it) }
    val reg = TagRegistry.build(conv)
    val resolved = resolvedReport(conv)
    val assignment = assignmentReport(reg, conv)
    val knownTags = KnownTagsEmitter.emit(reg, "datadog.trace.api", "KnownTags")

    // Remove obsolete generated files when the output changes.
    outDir.deleteRecursively()
    outDir.mkdirs()
    // KnownTags.java goes under java/<pkg> (added as a srcDir); the .txt reports sit at the root.
    val javaPkg = File(outDir, "java/datadog/trace/api").apply { mkdirs() }

    File(outDir, "resolved-tags.txt").writeText(resolved)
    File(outDir, "tag-assignment.txt").writeText(assignment)
    File(javaPkg, "KnownTags.java").writeText(knownTags)
  }

  /** resolved-tags.txt — the per-type resolved sets (composition check). */
  private fun resolvedReport(conv: TagConventions) = buildString {
    appendLine("# Resolved per-type tag sets (concrete span types).")
    val unmodeled = conv.unmodeledAppliesTargets()
    if (unmodeled.isNotEmpty()) {
      appendLine(
        """
        #
        # LAYOUT GAP: these mixins apply to span types not modeled here, so they
        # contribute to no resolved set below. Their tags ARE registered (an id is
        # identity, not layout) -- they simply occupy no per-type slot yet.
        """.trimIndent()
      )
      for ((mixin, missing) in unmodeled) {
        appendLine("#   $mixin -> ${missing.joinToString(", ")}")
      }
    }
    for (type in conv.concreteTypes()) {
      val tags = conv.resolve(type)
      appendLine(
        """

        $type  (${tags.size} tags):
        """.trimIndent()
      )
      for (t in tags) appendLine("  - ${t.name}")
    }
  }

  /** tag-assignment.txt — serials, ids, and the OpenTelemetry name mapping (identity check). */
  private fun assignmentReport(reg: TagRegistry, conv: TagConventions) = buildString {
    appendLine(
      """
      # Tag id assignment.  tags=${reg.tags.size}

      # TAGS     serial lvl int slot id                 required     name
      """.trimIndent()
    )
    for (t in reg.tags) {
      appendLine(
        "  %6d   %s   %s   %4s %-18s %-12s %s".format(
          Locale.ROOT,
          t.serial,
          if (t.traceLevel) "T" else "-",
          if (t.intercepted) "I" else "-",
          if (t.slot == TagRegistry.NO_SLOT) "-" else t.slot.toString(),
          "0x%016X".format(Locale.ROOT, t.id),
          t.required,
          t.name
        )
      )
    }
    appendLine(
      """

      # OPENTELEMETRY NAMES. idOf(otelName) resolves to the canonical tag's id; nameOf still
      # returns the Datadog name, openTelemetryNameOf returns the name below. (No distinct id.)
      """.trimIndent()
    )
    val otelPairs = reg.tags.mapNotNull { t -> t.otelName?.let { it to t.name } }.sortedBy { it.first }
    for ((otel, canonical) in otelPairs) {
      appendLine("  %-30s -> %s".format(Locale.ROOT, otel, canonical))
    }
    appendLine(
      """

      # DIRECTION-SCOPED OPENTELEMETRY NAMES. Each applies only on spans of the given direction, so
      # it is not in the tables above: a tag is emitted under it when its span has that direction,
      # and a value written under it is resolved to the tag once the span's direction is known.
      """.trimIndent()
    )
    val scoped =
      reg.tags
        .flatMap { t -> t.scopedOtelNames.map { (direction, otel) -> Triple(otel, direction, t.name) } }
        .sortedWith(compareBy({ it.first }, { it.second }))
    for ((otel, direction, canonical) in scoped) {
      appendLine("  %-30s %-9s -> %s".format(Locale.ROOT, otel, direction.yamlKey, canonical))
    }
    appendLine(
      """

      # CONCEPTS. Ids whose names are shared with other ids. An id's names never depend on the span;
      # only resolving a shared name to an id needs the span's kind, on the kinds listed.
      """.trimIndent()
    )
    for (t in reg.tags.filter { it.concept }) {
      appendLine(
        "  %-20s datadog %-14s canonical %-24s otel %-14s resolves on %s".format(
          Locale.ROOT,
          t.name,
          t.datadogName,
          t.canonicalName,
          t.otelName ?: t.datadogName,
          t.resolvesOn.joinToString(", ") { it.yamlKey },
        )
      )
    }
    appendLine(
      """

      # LEGACY NAMES. This tracer emits these Datadog names in place of the shared conventions'
      # canonical ones (tracer overlay `legacy-names:`). Only the emitted name resolves to the id.
      #   concept                    canonical                  emitted
      """.trimIndent()
    )
    val legacy = reg.tags.filter { it.canonicalName != it.datadogName }.sortedBy { it.canonicalName }
    for (t in legacy) {
      val concept = if (t.concept) t.name else t.canonicalName
      appendLine("  %-26s %-26s %s".format(Locale.ROOT, concept, t.canonicalName, t.datadogName))
    }
    appendLine(
      """

      # ROLES AND PROPAGATION. Keys that aren't stored tags (fields of the span, directives about the
      # trace, tags the tracer produces for the wire), and trace-level tags carried across processes.
      # Recorded only; ids don't encode them.
      #   name                       role       propagated derived-from
      """.trimIndent()
    )
    for (t in reg.tags.filter { it.role != TagConventions.Role.TAG || it.propagated }) {
      appendLine(
        "  %-26s %-10s %-10s %s".format(
          Locale.ROOT,
          t.name,
          t.role.yamlKey,
          if (t.propagated) "yes" else "-",
          t.derivedFrom ?: "-",
        )
      )
    }
    if (reg.serializerOnly.isNotEmpty()) {
      appendLine(
        """

        # SERIALIZER ONLY. Tracer-produced tags this tracer writes only in its serializer (overlay
        # `materialize: serializer`). They are declared, but have no id; KnownTags.SerializerOnly names them.
        """.trimIndent()
      )
      for (name in reg.serializerOnly) appendLine("  $name")
    }
    val warnings = conv.refWarnings
    appendLine(
      """

      # REF CHECKS. A ref is meant for a one-off borrowing. These refs look like structure a parent or a
      # mixin would express better. Warnings only; a redundant ref fails generation instead.  warnings=${warnings.size}
      """.trimIndent()
    )
    for (w in warnings) appendLine("  ${w.message}")
  }
}
