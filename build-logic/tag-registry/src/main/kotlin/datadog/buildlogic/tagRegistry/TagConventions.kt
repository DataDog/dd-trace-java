package datadog.buildlogic.tagRegistry

/**
 * Parses the tag conventions and resolves each span type's tags through `extends`, `include`,
 * and `applies`. Declarations carry names, types, requirement levels, and optional OpenTelemetry
 * renames. ID assignment and source generation are handled separately.
 */
class TagConventions private constructor(
  private val spanTypes: Map<String, SpanType>,
  private val mixins: Map<String, Mixin>,
  private val traceLevel: List<Tag>,
  /** Datadog names the tracer intercepts on the set-path, from the tracer overlay. */
  val interceptedNames: Set<String> = emptySet(),
  /**
   * Java constant bases that replace a sanitized name in KnownTags, by Datadog or OpenTelemetry name,
   * from the tracer overlay.
   */
  val javaNames: Map<String, String> = emptyMap(),
  /**
   * The shared conventions' name for each tag or concept whose Datadog name this tracer replaces with
   * a legacy name, keyed by the name this tracer uses as its identity: its legacy name for a plain
   * tag, its id for a concept. Empty without `legacy-names:`.
   */
  val canonicalNames: Map<String, String> = emptyMap(),
  /**
   * The conventions under their shared, canonical names, before this tracer's `legacy-names:` are
   * applied; null when there are none, since then the two are the same. Kept so the canonical names
   * are validated as well as this tracer's.
   */
  val canonical: TagConventions? = null,
  /** How this tracer materializes each tracer-produced tag it lists, from `materialize:`; see [Materialize]. */
  val materialize: Map<String, Materialize> = emptyMap(),
  /**
   * The ref checks' warnings for these conventions: the shared file's refs judged on the shared file
   * alone, and the tracer overlay's refs judged with the overlay applied. Errors fail parsing instead.
   */
  val refWarnings: List<RefFinding> = emptyList(),
) {
  /** The tags this tracer writes only in its serializer, so they get no tag id. */
  val serializerOnly: Set<String>
    get() = materialize.filterValues { it == Materialize.SERIALIZER }.keys

  /**
   * A tag's identity: its Datadog name, or a concept's id. A value, not a string, so no declared
   * name can be mistaken for a derived identity.
   */
  data class TagIdentity(val ddName: String) {
    /** How reports and generated constant names show the identity. */
    val label: String
      get() = ddName

    override fun toString() = label
  }

  /** One tag declaration: its identity, type, requirement level, and optional rename. */
  data class Tag(
    val identity: TagIdentity,
    val type: String,
    val required: String,
    /**
     * Explicit OpenTelemetry name from `otel-name`, or null when no rename is configured.
     * When a rename is configured, both names resolve to the same tag ID.
     *
     * An omitted `otel-name` and the reserved literal `none` both produce null. Exporters
     * currently use the Datadog name in either case; `none` does not suppress the tag yet.
     */
    val otelName: String? = null,
    /**
     * Applies a rename in every direction. Set `span-kind-neutral: true` only when both names
     * denote the same value on every span kind, such as `db.type` and `db.system`.
     *
     * A span type or mixin with `span-kind` otherwise scopes its renames to that direction.
     * This includes `internal` (spans with no direction). Scoped renames are recorded but kept
     * out of the generated lookup tables until resolution supports directions. This flag
     * will be removed then.
     *
     * Renames in scopes without a direction already apply everywhere. A concrete type with no
     * declared or inherited `span-kind` must still set this flag for a rename.
     *
     * The flag requires an `otel-name` and cannot be used on a tag declared per direction.
     */
    val spanKindNeutral: Boolean = false,
    /**
     * A concept from `concepts:`: an id whose Datadog name is shared with other ids, so the name alone
     * doesn't say which it is (peer.port is the remote server's port on a client span, the client's
     * port on a server span). Its names are fixed -- id to name never needs context; on which span
     * kinds its shared names mean this id follows from the span types that `concept-ref` it.
     */
    val concept: Boolean = false,
    /** A concept's Datadog name, when it differs from its id's name; null otherwise. */
    val datadogName: String? = null,
    /**
     * What the key is, from `role`; see [Role]. Recorded and reported only; it doesn't change generated
     * code. How a tracer handles fields and directives is that tracer's concern (Java intercepts them).
     */
    val role: Role = Role.TAG,
    /**
     * The value crosses process boundaries with the trace context, from `propagated: true`, as the
     * `_dd.p.*` tags do. Only trace-level tags can be propagated. Recorded and reported only.
     */
    val propagated: Boolean = false,
    /**
     * The tag this one is derived from, from `derived-from`, as `_sampling_priority_v1` is from
     * `sampling.priority`. Recorded and reported only.
     */
    val derivedFrom: String? = null,
  ) {
    /** The identity's label, as reports show it; see [TagIdentity.label]. */
    val name: String
      get() = identity.label

    /** The Datadog-namespace name, shared by the tags of a name declared per direction. */
    val ddName: String
      get() = identity.ddName

    /** The Datadog name the tag is emitted under: a concept's Datadog name, or the tag's own name. */
    val emittedName: String
      get() = datadogName ?: ddName
  }

  /**
   * What a key is. A [TAG] is a value stored with the span (the default). A [FIELD] is a property of the
   * span itself, such as its resource. A [DIRECTIVE] is an instruction about how the trace is handled,
   * such as `manual.keep`.
   *
   * The roles from [TRANSPORT] on form a family of tracer-produced roles: the tracer produces the value
   * itself, and instrumentation never sets it. Each tracer's overlay says, with `materialize:`, whether
   * it stores such a value like a tag or writes it only in its serializer. [TRANSPORT] is the first: a
   * value that exists for the wire, such as `_sampling_priority_v1`, the payload's form of the
   * `sampling.priority` directive.
   */
  enum class Role(val yamlKey: String, val tracerProduced: Boolean = false) {
    TAG("tag"),
    FIELD("field"),
    DIRECTIVE("directive"),
    TRANSPORT("transport", tracerProduced = true),
  }

  /**
   * How a tracer materializes a tracer-produced tag, from its overlay's `materialize:`. [STORED] (the
   * default) keeps it on the span like any tag. [SERIALIZER] writes it only in the serializer, so the
   * tracer gives it no tag id.
   */
  enum class Materialize(val yamlKey: String) {
    STORED("stored"),
    SERIALIZER("serializer"),
  }

  /**
   * A ref the checks flag: an [error] fails generation, a warning is reported only. [owners] are the span
   * types or mixins whose refs it is about.
   */
  data class RefFinding(val error: Boolean, val message: String, val owners: Set<String>)

  /**
   * Span direction, derived from `span-kind`: `server` and `consumer` are inbound, `client` and
   * `producer` are outbound, and `internal` has no direction.
   */
  enum class Direction(val yamlKey: String) {
    INBOUND("inbound"),
    OUTBOUND("outbound"),
    NONE("none"),
  }

  /**
   * The span kinds a concept's names can resolve on (those of the span types carrying it), as KnownTagCodec numbers them. A
   * span with no kind yet, a broker or a custom kind resolves no concept name.
   */
  enum class SpanKind(val yamlKey: String, val codecConstant: String) {
    SERVER("server", "KIND_SERVER"),
    CLIENT("client", "KIND_CLIENT"),
    PRODUCER("producer", "KIND_PRODUCER"),
    CONSUMER("consumer", "KIND_CONSUMER"),
    INTERNAL("internal", "KIND_INTERNAL"),
  }

  /** The OpenTelemetry name for [tag] on spans of [direction], or of every direction when null. */
  data class OtelMapping(val tag: TagIdentity, val otelName: String, val direction: Direction?)

  /**
   * A `{ ref: <dd-name>, required: <level> }` entry. It reuses a tag declared elsewhere, optionally
   * at a different requirement level; its type and otel-name always come from that declaration.
   * [name] is the referenced tag's identity, resolved by direction when the name is declared per
   * direction.
   */
  data class Ref(
    val identity: TagIdentity,
    val required: String?,
    /** Written `concept-ref`: it names a concept from `concepts:`, so readers know where to look. */
    val concept: Boolean = false,
  )

  data class SpanType(
    val name: String,
    val abstract: Boolean,
    val extends: String?,
    val include: List<String>,
    val tags: List<Tag>,
    val refs: List<Ref> = emptyList(),
    /** The direction set by this type's own `span-kind`, or null; see [directionOf] for inheritance. */
    val direction: Direction? = null,
    /** This type's own `span-kind`, or null; see [kindOf] for inheritance. */
    val kind: SpanKind? = null,
  )

  /**
   * A reusable tag set. When `span-kind` is present, receiving concrete span types must have
   * the same declared or inherited direction. Renames are scoped to that direction unless
   * `span-kind-neutral` widens them to every direction.
   */
  data class Mixin(
    val name: String,
    val appliesAll: Boolean,
    val appliesTo: Set<String>,
    val tags: List<Tag>,
    val refs: List<Ref> = emptyList(),
    /** The direction set by this mixin's `span-kind`, or null for a mixin of any direction. */
    val direction: Direction? = null,
  )

  private val declarations: Map<TagIdentity, Tag> by lazy {
    allDeclaredTags().associateBy { it.identity }
  }

  /** The tag a [Ref] names, at the ref's requirement level when it overrides one. */
  private fun materialize(ref: Ref): Tag {
    val decl = declarations.getValue(ref.identity)
    return if (ref.required == null) decl else decl.copy(required = ref.required)
  }

  /** Returns the names of non-abstract span types in sorted order. */
  fun concreteTypes(): List<String> = spanTypes.values.filter { !it.abstract }.map { it.name }.sorted()

  /**
   * Resolves tags from the root ancestor to the requested type, then adds mixins whose
   * `applies` matches the type or an ancestor.
   *
   * Each type contributes its declarations, included mixins, then references. Duplicate
   * names keep their first position; references can override requirement levels. References
   * from `applies` mixins add only missing tags.
   */
  fun resolve(typeName: String): List<Tag> {
    val result = LinkedHashMap<TagIdentity, Tag>()
    fun add(t: Tag) = result.putIfAbsent(t.identity, t)
    fun applyRef(r: Ref) {
      val current = result[r.identity]
      // Re-putting an existing key keeps its LinkedHashMap position.
      result[r.identity] =
        when {
          current == null -> materialize(r)
          r.required == null -> current
          else -> current.copy(required = r.required)
        }
    }

    val chain = chainOf(spanTypes, typeName)
    for (st in chain.asReversed()) {
      st.tags.forEach { add(it) }
      for (mixinName in st.include) {
        mixins[mixinName]?.let { mx ->
          mx.tags.forEach { add(it) }
          mx.refs.forEach { applyRef(it) }
        }
      }
      st.refs.forEach { applyRef(it) }
    }
    for (mx in appliedMixins(mixins, chain)) {
      mx.tags.forEach { add(it) }
      mx.refs.forEach { if (it.identity !in result) add(materialize(it)) }
    }
    return result.values.toList()
  }

  /**
   * Checks every `ref` and `concept-ref`. A ref is meant for a one-off borrowing; a tag several span
   * types carry for one reason belongs on their parent or in a mixin.
   *
   * An error: a ref to a tag the span type already carries from a parent or a mixin, unless it changes
   * the tag's requirement level there. A ref in a mixin is an error when every span type the mixin
   * reaches already carries the tag without it.
   *
   * Two warnings, reported only: a tag that two or more span types outside its declaring scope ref
   * (a mixin or a common parent would say it once), and a ref to a tag declared on an unrelated branch
   * of the span types. Concept refs are exempt from the warnings, since `concept-ref` is how a concept
   * is meant to be used.
   */
  fun refFindings(): List<RefFinding> {
    val decls = allDeclaredTags().associateBy { it.identity }
    fun level(r: Ref, current: String?) = r.required ?: current ?: decls[r.identity]?.required ?: "optional"
    val cache = HashMap<Triple<String, Boolean, String?>, Map<TagIdentity, String>>()

    // The tags a span type carries, by requirement level: without its own refs, or without one mixin.
    fun carried(typeName: String, skipOwnRefs: Boolean, skipMixin: String?): Map<TagIdentity, String> = cache.getOrPut(Triple(typeName, skipOwnRefs, skipMixin)) {
      val out = LinkedHashMap<TagIdentity, String>()
      val chain = chainOf(spanTypes, typeName)
      for (st in chain.asReversed()) {
        st.tags.forEach { out.putIfAbsent(it.identity, it.required) }
        for (name in st.include) {
          if (name == skipMixin) continue
          val mx = mixins[name] ?: continue
          mx.tags.forEach { out.putIfAbsent(it.identity, it.required) }
          mx.refs.forEach { out[it.identity] = level(it, out[it.identity]) }
        }
        if (!(skipOwnRefs && st.name == typeName)) st.refs.forEach { out[it.identity] = level(it, out[it.identity]) }
      }
      for (mx in appliedMixins(mixins, chain)) {
        if (mx.name == skipMixin) continue
        mx.tags.forEach { out.putIfAbsent(it.identity, it.required) }
        mx.refs.forEach { out.putIfAbsent(it.identity, level(it, null)) }
      }
      out
    }
    fun reaches(mx: Mixin, typeName: String): Boolean {
      val chain = chainOf(spanTypes, typeName)
      return chain.any { mx.name in it.include } || appliedMixins(mixins, chain).any { it.name == mx.name }
    }
    val concrete = spanTypes.values.filter { !it.abstract }.map { it.name }.sorted()
    val findings = ArrayList<RefFinding>()

    val borrowings = ArrayList<Pair<String, Ref>>() // type refs that aren't redundant
    for (st in spanTypes.values.sortedBy { it.name }) {
      if (st.refs.isEmpty()) continue
      val without = carried(st.name, skipOwnRefs = true, skipMixin = null)
      for (r in st.refs) {
        val inherited = without[r.identity]
        if (inherited != null && (r.required == null || r.required == inherited)) {
          findings +=
            RefFinding(
              true,
              "span type '${st.name}' refs '${r.identity.ddName}', which it already carries from a parent or " +
                "a mixin; drop the ref",
              setOf(st.name),
            )
        } else {
          borrowings += st.name to r
        }
      }
    }
    for (mx in mixins.values.sortedBy { it.name }) {
      if (mx.refs.isEmpty()) continue
      val targets = concrete.filter { reaches(mx, it) }
      if (targets.isEmpty()) continue
      for (r in mx.refs) {
        if (targets.all { r.identity in carried(it, skipOwnRefs = false, skipMixin = mx.name) }) {
          findings +=
            RefFinding(
              true,
              "mixin '${mx.name}' refs '${r.identity.ddName}', which every span type it reaches already carries; " +
                "drop the ref",
              setOf(mx.name),
            )
        }
      }
    }

    // Warnings, for plain refs on span types only.
    val outside = HashMap<TagIdentity, MutableList<String>>()
    for ((typeName, r) in borrowings) {
      if (r.concept) continue
      val declaringType = spanTypes.values.firstOrNull { st -> st.tags.any { it.identity == r.identity } }
      val declaringMixin = mixins.values.firstOrNull { mx -> mx.tags.any { it.identity == r.identity } }
      val chain = chainOf(spanTypes, typeName).map { it.name }
      val inScope =
        when {
          declaringType != null -> declaringType.name in chain
          declaringMixin != null -> reaches(declaringMixin, typeName)
          else -> true
        }
      if (inScope) continue
      outside.getOrPut(r.identity) { ArrayList() } += typeName
      if (declaringType != null) {
        val common = chainOf(spanTypes, declaringType.name).map { it.name }.filter { it in chain && it != "base" }
        if (common.isEmpty()) {
          findings +=
            RefFinding(
              false,
              "span type '$typeName' refs '${r.identity.ddName}', declared on '${declaringType.name}', an unrelated " +
                "branch of the span types",
              setOf(typeName),
            )
        }
      }
    }
    for ((identity, types) in outside.toSortedMap(compareBy { it.ddName })) {
      if (types.size < 2) continue
      findings +=
        RefFinding(
          false,
          "'${identity.ddName}' is ref'd by ${types.sorted().joinToString(", ")}, outside where it's declared; " +
            "a mixin or a common parent would say it once",
          types.toSet(),
        )
    }
    return findings
  }

  /** Returns the tags declared in `trace_level`, which are set once per trace, not per span. */
  fun traceLevelTags(): List<Tag> = traceLevel

  /** Includes every declaration, even from mixins whose span types are not modeled yet. */
  fun allDeclaredTags(): List<Tag> = buildList {
    addAll(traceLevel)
    spanTypes.toSortedMap().values.forEach { addAll(it.tags) }
    mixins.toSortedMap().values.forEach { addAll(it.tags) }
  }.distinctBy { it.identity }

  /**
   * Returns mixins with `applies` targets missing from `span_types`, paired with the missing names.
   *
   * These targets are reported in `resolved-tags.txt` without failing generation. The mixin's
   * tags are still registered, and any matching declared span types still receive them.
   */
  fun unmodeledAppliesTargets(): List<Pair<String, List<String>>> = mixins.values
    .sortedBy { it.name }
    .mapNotNull { mx ->
      val missing = mx.appliesTo.filter { it !in spanTypes }.sorted()
      if (missing.isEmpty()) null else mx.name to missing
    }

  /**
   * Returns each tag's OpenTelemetry name and the direction it applies in. A rename in a scope
   * without a direction (`trace_level`, a span type or mixin without a `span-kind`), or marked
   * `span-kind-neutral`, applies in every direction (a null direction). An unmarked rename in a
   * directional scope applies only in that scope's direction.
   */
  fun otelMappings(): List<OtelMapping> = buildList {
    fun add(t: Tag, direction: Direction?) {
      val otel = t.otelName ?: return
      add(OtelMapping(t.identity, otel, direction.takeUnless { t.spanKindNeutral }))
    }
    traceLevel.forEach { add(it, null) }
    for (st in spanTypes.toSortedMap().values) {
      val direction = directionOf(spanTypes, st)
      st.tags.forEach { add(it, direction) }
    }
    for (mx in mixins.toSortedMap().values) {
      mx.tags.forEach { add(it, mx.direction) }
    }
  }

  /**
   * For each concept, the span kinds on which its shared names resolve to it: the kinds of the
   * concrete span types that carry it (by `concept-ref`, directly or through a mixin). A type with no
   * span-kind contributes none.
   */
  fun conceptKinds(): Map<TagIdentity, Set<SpanKind>> {
    val kinds = LinkedHashMap<TagIdentity, MutableSet<SpanKind>>()
    for (type in concreteTypes()) {
      val kind = chainOf(spanTypes, type).firstNotNullOfOrNull { it.kind } ?: continue
      for (t in resolve(type)) {
        if (t.concept) kinds.getOrPut(t.identity) { java.util.EnumSet.noneOf(SpanKind::class.java) }.add(kind)
      }
    }
    return kinds
  }

  /**
   * Rejects a concrete span type that would carry one name twice, under its Datadog names or its
   * OpenTelemetry names (a tag with no rename passes through under its Datadog name). [scheme] says
   * which names are checked, canonical or legacy, so a writer never needs a runtime guard.
   */
  fun validateUniqueNamesPerType(scheme: String) {
    val namings: List<Pair<String, (Tag) -> String>> =
      listOf("Datadog" to { t -> t.emittedName }, "OpenTelemetry" to { t -> t.otelName ?: t.emittedName })
    for (type in concreteTypes()) {
      val tags = resolve(type)
      for ((label, nameOf) in namings) {
        val owners = HashMap<String, String>()
        for (t in tags) {
          val name = nameOf(t)
          val prev = owners.put(name, t.ddName)
          require(prev == null) {
            "span type '$type' would carry $label name '$name' twice under the $scheme names, for " +
              "'$prev' and '${t.ddName}'"
          }
        }
      }
    }
  }

  companion object {
    private val SPAN_KIND_DIRECTIONS =
      mapOf(
        "server" to Direction.INBOUND,
        "consumer" to Direction.INBOUND,
        "client" to Direction.OUTBOUND,
        "producer" to Direction.OUTBOUND,
        "internal" to Direction.NONE,
      )

    private fun chainOf(spanTypes: Map<String, SpanType>, typeName: String): List<SpanType> {
      val chain = ArrayList<SpanType>()
      var current: SpanType? = spanTypes[typeName]
      while (current != null) {
        chain.add(current)
        current = current.extends?.let { spanTypes[it] }
      }
      return chain
    }

    /** The mixins whose `applies` matches a type in [chain]. */
    private fun appliedMixins(mixins: Map<String, Mixin>, chain: List<SpanType>): List<Mixin> {
      val chainNames = chain.map { it.name }.toSet()
      return mixins.values.filter { mx -> mx.appliesAll || mx.appliesTo.any { it in chainNames } }
    }

    /** The type's own or nearest inherited `span-kind` direction, or null when none is declared. */
    private fun directionOf(spanTypes: Map<String, SpanType>, st: SpanType): Direction? = chainOf(spanTypes, st.name).firstNotNullOfOrNull { it.direction }

    /** The tracer overlay's `tags`, as a mixin that applies to no span type; empty when none. */
    private fun overlayMixin(overlay: Map<String, Any?>): Map<String, Mixin> {
      val tags = tagList(overlay["tags"])
      if (tags.isEmpty()) return emptyMap()
      return mapOf(
        OVERLAY_MIXIN to
          Mixin(name = OVERLAY_MIXIN, appliesAll = false, appliesTo = emptySet(), tags = tags, refs = emptyList())
      )
    }

    /** A span type declaration, from the shared conventions or a tracer overlay. */
    @Suppress("UNCHECKED_CAST")
    private fun parseSpanType(name: String, v: Any?): SpanType {
      require(v is Map<*, *>) { "span type '$name' must be a mapping" }
      val m = v as Map<String, Any?>
      require(m["abstract"] == null || m["abstract"] is Boolean) { "span type '$name' abstract must be a boolean" }
      require(m["extends"] == null || m["extends"] is String) { "span type '$name' extends must be a span type name" }
      val include = m["include"]
      require(include == null || (include is List<*> && include.all { it is String })) {
        "span type '$name' include must be a list of mixin names"
      }
      return SpanType(
        name = name,
        abstract = (m["abstract"] as? Boolean) ?: false,
        extends = m["extends"] as? String,
        include = (m["include"] as? List<String>) ?: emptyList(),
        tags = tagList(m["tags"]),
        refs = refList(m["tags"]),
        direction = parseDirection(m, "span type '$name'"),
        kind = SpanKind.entries.firstOrNull { it.yamlKey == m["span-kind"] },
      )
    }

    /** A mixin declaration, from the shared conventions or a tracer overlay. */
    @Suppress("UNCHECKED_CAST")
    private fun parseMixin(name: String, v: Any?): Mixin {
      require(v is Map<*, *>) { "mixin '$name' must be a mapping" }
      val m = v as Map<String, Any?>
      val applies = m["applies"]
      require(applies == null || applies == "all" || (applies is List<*> && applies.all { it is String })) {
        "mixin '$name' applies must be 'all' or a list of span types"
      }
      return Mixin(
        name = name,
        appliesAll = applies == "all",
        appliesTo = if (applies is List<*>) (applies as List<String>).toSet() else emptySet(),
        tags = tagList(m["tags"]),
        refs = refList(m["tags"]),
        direction = parseDirection(m, "mixin '$name'"),
      )
    }

    /** Reads `span-kind` as the direction it sets, or null when absent. */
    private fun parseDirection(m: Map<String, Any?>, owner: String): Direction? {
      val spanKind = m["span-kind"]
      require(spanKind == null || spanKind in SPAN_KIND_DIRECTIONS) {
        "$owner span-kind must be one of ${SPAN_KIND_DIRECTIONS.keys}"
      }
      return (spanKind as String?)?.let { SPAN_KIND_DIRECTIONS.getValue(it) }
    }

    /** The synthetic mixin holding the tracer overlay's tags; it applies to no span type. */
    const val OVERLAY_MIXIN = "tracer overlay"

    /** The synthetic mixin holding the `concepts:` section; it applies to no span type. */
    const val CONCEPTS_MIXIN = "concepts"

    /**
     * The `concepts:` section: ids whose names are shared, declared once each. Span types and mixins
     * reference them with `concept-ref`. Held as a mixin that applies to no span type.
     */
    private fun conceptsMixin(root: Map<String, Any?>): Map<String, Mixin> {
      val raw = root["concepts"] ?: return emptyMap()
      require(raw is List<*>) { "concepts must be a list of concept declarations" }
      val tags = raw.map { entry ->
        require(entry is Map<*, *> && entry.containsKey("concept")) {
          "each entry in concepts must declare a `concept:`, not $entry"
        }
        @Suppress("UNCHECKED_CAST")
        parseConcept(entry as Map<String, Any?>)
      }
      return mapOf(
        CONCEPTS_MIXIN to Mixin(name = CONCEPTS_MIXIN, appliesAll = false, appliesTo = emptySet(), tags = tags)
      )
    }

    /** What a java_names entry must be: an upper-case Java identifier, used as a constant base. */
    private val JAVA_CONSTANT_BASE = Regex("[A-Z][A-Z0-9_]*")

    /** The tracer overlay section mapping concepts to this tracer's legacy Datadog names. */
    const val LEGACY_NAMES = "legacy-names"

    /**
     * Parses [root], the language-agnostic conventions, plus [overlay], this tracer's own additions:
     * `tags` declares keys that exist only to be routed (e.g. `resource.name`), so each is
     * intercepted; `span_types` declares this tracer's own span types, each extending a shared one
     * (e.g. servlet's request extends http.server); `mixins` declares this tracer's cross-cutting
     * tags, each mixin pushed onto span types with `applies`; `intercepted` adds the declared tags
     * the tracer also routes; `java_names` gives a tag or OpenTelemetry name its own KnownTags
     * constant base; and `legacy-names` maps concepts to this tracer's Datadog names. `intercepted`
     * and `java_names` use this tracer's names.
     *
     * A `legacy-names` key is a concept's id, or a plain tag's shared Datadog name; its value is the
     * Datadog name this tracer emits instead of the shared, canonical one. The returned conventions
     * use the legacy names throughout, as if the shared file had declared them, so ids, serials,
     * constants and name tables are what they would be without the mapping. [canonical] keeps the
     * shared names, validated the same way. Canonical names are not added to name resolution: a
     * canonical spelling written by name stays a custom tag.
     */
    fun parse(root: Map<String, Any?>, overlay: Map<String, Any?> = emptyMap()): TagConventions {
      val legacy = parseLegacyNames(overlay[LEGACY_NAMES])
      if (legacy.isEmpty()) {
        val conv = parseCanonical(root, overlay - LEGACY_NAMES)
        conv.validateUniqueNamesPerType("canonical")
        return conv
      }
      // The shared names, checked on their own. intercepted lists this tracer's names, so map them
      // back; java_names name this tracer's constants, so they have no canonical meaning. Only a
      // plain tag's entry matters here: intercepted never lists a concept's shared name (peer.port),
      // so which of a shared name's keys this map keeps makes no difference.
      val legacyToKey = legacy.entries.associate { (key, name) -> name to key }
      val canonicalOverlay = LinkedHashMap(overlay - LEGACY_NAMES - "java_names")
      (overlay["intercepted"] as? List<*>)?.let { names ->
        canonicalOverlay["intercepted"] = names.map { legacyToKey[it] ?: it }
      }
      val canonical = parseCanonical(root, canonicalOverlay)
      canonical.validateUniqueNamesPerType("canonical")

      val declared = canonical.allDeclaredTags().associateBy { it.ddName }
      for ((key, name) in legacy) {
        val tag = requireNotNull(declared[key]) {
          "$LEGACY_NAMES maps '$key', which is neither a concept nor a tag in the conventions. Key each " +
            "legacy name by a concept's id, or by a tag's shared Datadog name."
        }
        require(name != tag.emittedName) {
          "$LEGACY_NAMES maps '$key' to '$name', which is already its Datadog name; drop the entry"
        }
      }
      // Only concepts may share a Datadog name, kept apart by span kind (which TagRegistry checks).
      // Later checks would also reject these collisions; this one runs first so the error names
      // legacy-names as the cause.
      for ((name, owners) in declared.values.groupBy { legacy[it.ddName] ?: it.emittedName }) {
        if (owners.size < 2 || owners.all { it.concept }) continue
        throw IllegalArgumentException(
          "Datadog name '$name' would name both ${owners.joinToString(" and ") { "'${it.ddName}'" }} once " +
            "$LEGACY_NAMES are applied. Only concepts may share a name, where span kinds keep them apart."
        )
      }

      val plainRenames = legacy.filterKeys { !declared.getValue(it).concept }
      val conceptRenames = legacy.filterKeys { declared.getValue(it).concept }
      val localized =
        parseCanonical(
          localize(root, plainRenames, conceptRenames),
          localize(overlay - LEGACY_NAMES, plainRenames, conceptRenames),
        )
      localized.validateUniqueNamesPerType("legacy")
      val canonicalNames =
        plainRenames.entries.associate { (key, name) -> name to key } +
          conceptRenames.keys.associateWith { declared.getValue(it).emittedName }
      return TagConventions(
        localized.spanTypes,
        localized.mixins,
        localized.traceLevel,
        localized.interceptedNames,
        localized.javaNames,
        canonicalNames,
        canonical,
        localized.materialize,
        canonical.refWarnings,
      )
    }

    /** Reads `legacy-names:`, a mapping of concepts to nonblank Datadog names. */
    private fun parseLegacyNames(raw: Any?): Map<String, String> {
      if (raw == null) return emptyMap()
      require(raw is Map<*, *>) { "$LEGACY_NAMES must be a mapping of concepts to this tracer's Datadog names" }
      return raw.entries.associate { (key, name) ->
        require(key is String && name is String && name.isNotBlank()) {
          "$LEGACY_NAMES maps '$key' to '$name', not to a Datadog name"
        }
        key to name
      }
    }

    /**
     * Rewrites a conventions document so each renamed plain tag is declared, and referenced, under its
     * legacy name, and each renamed concept carries its legacy name as its Datadog name.
     */
    @Suppress("UNCHECKED_CAST")
    private fun localize(
      doc: Map<String, Any?>,
      plainRenames: Map<String, String>,
      conceptRenames: Map<String, String>,
    ): Map<String, Any?> {
      fun entry(e: Any?): Any? {
        if (e !is Map<*, *>) return e
        val m = LinkedHashMap(e as Map<String, Any?>)
        when {
          m.containsKey("concept") -> conceptRenames[m["concept"]]?.let { m["dd-name"] = it }
          m.containsKey("ref") -> plainRenames[m["ref"]]?.let { m["ref"] = it }
          m.containsKey("dd-name") -> plainRenames[m["dd-name"]]?.let { m["dd-name"] = it }
        }
        return m
      }
      fun entries(list: Any?): Any? = (list as? List<*>)?.map(::entry) ?: list
      fun container(c: Any?): Any? {
        if (c !is Map<*, *>) return c
        val m = LinkedHashMap(c as Map<String, Any?>)
        if (m.containsKey("tags")) m["tags"] = entries(m["tags"])
        return m
      }
      fun section(s: Any?): Any? = (s as? Map<String, Any?>)?.mapValues { (_, v) -> container(v) } ?: s
      val out = LinkedHashMap(doc)
      for (key in listOf("span_types", "mixins")) if (out.containsKey(key)) out[key] = section(out[key])
      if (out.containsKey("trace_level")) out["trace_level"] = container(out["trace_level"])
      for (key in listOf("tags", "concepts")) if (out.containsKey(key)) out[key] = entries(out[key])
      return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseCanonical(root: Map<String, Any?>, overlay: Map<String, Any?>): TagConventions {
      require(root["mixins"] !is Map<*, *> || CONCEPTS_MIXIN !in (root["mixins"] as Map<*, *>)) {
        "'$CONCEPTS_MIXIN' is reserved for the concepts section; rename the mixin"
      }
      for (section in listOf("span_types", "mixins", "trace_level")) {
        require(root[section] == null || root[section] is Map<*, *>) { "$section must be a mapping" }
      }
      // LEGACY_NAMES is not here: parse() removes it first, so a caller that forgets fails loudly.
      val overlayKeys = setOf("tags", "span_types", "mixins", "intercepted", "java_names", MATERIALIZE)
      require(overlay.keys.all { it in overlayKeys }) {
        "the tracer overlay may only declare $overlayKeys, not ${overlay.keys - overlayKeys}"
      }
      require(refList(overlay["tags"]).isEmpty()) { "tracer overlay tags must be declarations, not refs" }
      val interceptedRaw = overlay["intercepted"]
      require(interceptedRaw == null || (interceptedRaw is List<*> && interceptedRaw.all { it is String })) {
        "intercepted must be a list of Datadog tag names"
      }
      val javaNamesRaw = overlay["java_names"]
      require(javaNamesRaw == null || javaNamesRaw is Map<*, *>) {
        "java_names must be a mapping of tag names to Java constant bases"
      }
      val javaNames = (javaNamesRaw as? Map<*, *>).orEmpty().entries.associate { (tag, base) ->
        require(tag is String && base is String && JAVA_CONSTANT_BASE.matches(base)) {
          "java_names maps '$tag' to '$base', not to an upper-case Java identifier"
        }
        tag to base
      }
      // An overlay tag exists only to be routed, so it is intercepted without being listed.
      val intercepted =
        ((interceptedRaw as? List<String>) ?: emptyList()).toSet() +
          tagList(overlay["tags"]).map { it.ddName }
      val rootSpanTypes = ((root["span_types"] as? Map<String, Any?>) ?: emptyMap()).mapValues { (name, v) -> parseSpanType(name, v) }
      require(overlay["span_types"] == null || overlay["span_types"] is Map<*, *>) {
        "tracer overlay span_types must be a mapping"
      }
      // A tracer's span type extends a shared concept with tags only this tracer sets (servlet's
      // request on http.server, say).
      val overlaySpanTypes =
        ((overlay["span_types"] as? Map<String, Any?>) ?: emptyMap()).mapValues { (name, v) ->
          require(name !in rootSpanTypes) { "tracer overlay span type '$name' reuses the name of a shared span type" }
          val spanType = parseSpanType(name, v)
          require(spanType.extends != null) { "tracer overlay span type '$name' must extend a span type" }
          spanType
        }
      val parsedSpanTypes = rootSpanTypes + overlaySpanTypes

      require(overlay["mixins"] == null || overlay["mixins"] is Map<*, *>) {
        "tracer overlay mixins must be a mapping"
      }
      val rootMixins = ((root["mixins"] as? Map<String, Any?>) ?: emptyMap()).mapValues { (name, v) -> parseMixin(name, v) }
      // A shared span type can't `include` a tracer's mixin by name, so an overlay mixin pushes
      // itself onto shared types with `applies`.
      val overlayMixins =
        ((overlay["mixins"] as? Map<String, Any?>) ?: emptyMap()).mapValues { (name, v) ->
          require(name !in rootMixins && name != OVERLAY_MIXIN) {
            "tracer overlay mixin '$name' reuses the name of a shared mixin"
          }
          val mixin = parseMixin(name, v)
          require(mixin.appliesAll || mixin.appliesTo.isNotEmpty()) {
            "tracer overlay mixin '$name' must say which span types it applies to"
          }
          mixin
        }
      val parsedMixins = rootMixins + overlayMixins + overlayMixin(overlay) + conceptsMixin(root)

      for (spanType in parsedSpanTypes.values) {
        for (included in spanType.include) {
          require(included in parsedMixins) {
            "span type '${spanType.name}' includes unknown mixin '$included'"
          }
        }
        val visited = HashSet<String>()
        var current: SpanType? = spanType
        while (current != null) {
          val name = current.name
          require(visited.add(name)) { "span type '${spanType.name}' has cyclic extends at '$name'" }
          current = current.extends?.let { parent ->
            requireNotNull(parsedSpanTypes[parent]) { "span type '$name' extends unknown span type '$parent'" }
          }
        }
      }

      // Trace-level tags pass through under their Datadog name for now; their OTel mapping (resource
      // attributes) is a follow-on. TODO(otel follow-on).
      val traceLevelRaw = (root["trace_level"] as? Map<String, Any?>)?.get("tags")
      val traceLevel = tagList(traceLevelRaw, allowPropagated = true)
      require(refList(traceLevelRaw).isEmpty()) { "trace_level tags must be declarations, not refs" }

      validateInheritedDirections(parsedSpanTypes)
      validateMixinDirections(parsedSpanTypes, parsedMixins)
      val names = declaredNames(parsedSpanTypes, parsedMixins, traceLevel)
      for (st in parsedSpanTypes.values) requireDeclared(names, st.refs, "span type '${st.name}'")
      for (mx in parsedMixins.values) requireDeclared(names, mx.refs, "mixin '${mx.name}'")
      validateOtelNameScope(parsedSpanTypes, parsedMixins, traceLevel)
      val materialize = parseMaterialize(overlay[MATERIALIZE])
      val conv =
        TagConventions(parsedSpanTypes, parsedMixins, traceLevel, intercepted, javaNames, materialize = materialize)
      validateRefKinds(conv, parsedSpanTypes.values.flatMap { it.refs } + parsedMixins.values.flatMap { it.refs })
      val byName = conv.allDeclaredTags().associateBy { it.ddName }
      for (name in intercepted) {
        val tag = requireNotNull(byName[name]) { "intercepted tag '$name' is not declared" }
        require(!tag.role.tracerProduced) {
          "intercepted tag '$name' has role '${tag.role.yamlKey}': the tracer produces it, so nothing sets it to intercept"
        }
      }
      for ((name, how) in materialize) {
        val tag = requireNotNull(byName[name]) { "$MATERIALIZE names '$name', which is not declared" }
        require(tag.role.tracerProduced) {
          "$MATERIALIZE says how to write '$name' (${how.yamlKey}), but its role is '${tag.role.yamlKey}'. " +
            "Only tracer-produced roles, such as transport, are materialized."
        }
      }
      for (tag in byName.values) {
        val from = tag.derivedFrom ?: continue
        require(from in byName) { "tag '${tag.name}' is derived from '$from', which is not declared" }
      }
      val checks = refChecks(root, overlay, conv)
      val errors = checks.filter { it.error }
      require(errors.isEmpty()) { errors.joinToString("\n") { it.message } }
      return TagConventions(
        parsedSpanTypes,
        parsedMixins,
        traceLevel,
        intercepted,
        javaNames,
        materialize = materialize,
        refWarnings = checks.filter { !it.error },
      )
    }

    /**
     * The ref checks for [overlay] on [root]: the shared file's refs judged on the shared file alone, so
     * an overlay can't make them wrong, and the overlay's own refs judged with the overlay applied.
     * [combined] is the two together, when already built.
     */
    @Suppress("UNCHECKED_CAST")
    private fun refChecks(
      root: Map<String, Any?>,
      overlay: Map<String, Any?>,
      combined: TagConventions? = null,
    ): List<RefFinding> {
      val owned =
        ((overlay["span_types"] as? Map<String, Any?>)?.keys.orEmpty() + (overlay["mixins"] as? Map<String, Any?>)?.keys.orEmpty())
      val shared = structural(root, emptyMap()).refFindings()
      if (owned.isEmpty()) return shared
      val withOverlay = (combined ?: structural(root, overlay)).refFindings().filter { f -> f.owners.any { it in owned } }
      return shared + withOverlay
    }

    /** The span types and mixins of [root] and [overlay], parsed without the other validations. */
    @Suppress("UNCHECKED_CAST")
    private fun structural(root: Map<String, Any?>, overlay: Map<String, Any?>): TagConventions {
      fun types(doc: Map<String, Any?>) = ((doc["span_types"] as? Map<String, Any?>) ?: emptyMap()).mapValues { (n, v) -> parseSpanType(n, v) }
      fun mixins(doc: Map<String, Any?>) = ((doc["mixins"] as? Map<String, Any?>) ?: emptyMap()).mapValues { (n, v) -> parseMixin(n, v) }
      val traceLevel = tagList((root["trace_level"] as? Map<String, Any?>)?.get("tags"), allowPropagated = true)
      return TagConventions(
        types(root) + types(overlay),
        mixins(root) + mixins(overlay) + overlayMixin(overlay) + conceptsMixin(root),
        traceLevel,
      )
    }

    /** The tracer overlay section saying how this tracer writes each tracer-produced tag. */
    const val MATERIALIZE = "materialize"

    /** Reads `materialize:`, a mapping of tag names to `stored` or `serializer`. */
    private fun parseMaterialize(raw: Any?): Map<String, Materialize> {
      if (raw == null) return emptyMap()
      require(raw is Map<*, *>) { "$MATERIALIZE must be a mapping of tag names to ${Materialize.entries.map { it.yamlKey }}" }
      return raw.entries.associate { (name, how) ->
        val m = Materialize.entries.firstOrNull { it.yamlKey == how }
        require(name is String && m != null) {
          "$MATERIALIZE maps '$name' to '$how', which must be one of ${Materialize.entries.map { it.yamlKey }}"
        }
        name to m
      }
    }

    /**
     * Runs only the ref checks for [overlay] against [root], without the other validations or legacy
     * names: overlays that aren't a generator input yet (the other tracers' drafts) don't pass them all.
     */
    fun refFindingsOf(root: Map<String, Any?>, overlay: Map<String, Any?>): List<RefFinding> = refChecks(root, overlay)

    /**
     * Rejects a type whose declared direction differs from its nearest directional ancestor.
     * Ancestor tags retain their direction, so changing it could give a type both identities
     * of a Datadog name declared per direction.
     */
    private fun validateInheritedDirections(spanTypes: Map<String, SpanType>) {
      for (st in spanTypes.values) {
        val direction = st.direction ?: continue
        val ancestor = st.extends?.let { chainOf(spanTypes, it) }?.firstOrNull { it.direction != null } ?: continue
        require(direction == ancestor.direction) {
          "span type '${st.name}' (${direction.yamlKey}) changes the direction it inherits from " +
            "'${ancestor.name}' (${ancestor.direction!!.yamlKey})"
        }
      }
    }

    /**
     * Restricts directional mixins to concrete types with the same declared or inherited
     * direction. Checks inherited `include` entries and `applies` targeting any ancestor.
     * This prevents mixins from contributing both directions of a shared Datadog name.
     */
    private fun validateMixinDirections(spanTypes: Map<String, SpanType>, mixins: Map<String, Mixin>) {
      for (st in spanTypes.values.filter { !it.abstract }) {
        val chain = chainOf(spanTypes, st.name)
        val reaching = chain.flatMap { it.include }.mapNotNull { mixins[it] } + appliedMixins(mixins, chain)
        val direction = directionOf(spanTypes, st)
        for (mx in reaching.distinct()) {
          val mixinDirection = mx.direction ?: continue
          require(direction == mixinDirection) {
            "span type '${st.name}' (${direction?.yamlKey ?: "no span-kind"}) receives mixin '${mx.name}', " +
              "which is ${mixinDirection.yamlKey}"
          }
        }
      }
    }

    /**
     * Uses `dd-name` as the identity of each declaration, and returns the declared names. A name may
     * be declared only once: reuse a tag with `{ ref: <dd-name>, required: <level> }`, which may
     * override only `required`. A name declared once per direction means a different thing on in and
     * out spans, so it fails and asks for concepts instead.
     */
    private fun declaredNames(
      spanTypes: Map<String, SpanType>,
      mixins: Map<String, Mixin>,
      traceLevel: List<Tag>,
    ): Set<String> {
      data class Declaration(val container: String, val direction: Direction?)
      val byName = LinkedHashMap<String, MutableList<Declaration>>()
      fun declare(container: String, direction: Direction?, t: Tag) {
        byName.getOrPut(t.name) { ArrayList() }.add(Declaration(container, direction))
      }
      traceLevel.forEach { declare("<trace>", null, it) }
      spanTypes.values.forEach { st -> st.tags.forEach { declare(st.name, directionOf(spanTypes, st), it) } }
      mixins.values.forEach { mx ->
        mx.tags.forEach { declare("mixin ${mx.name}", mx.direction, it) }
      }

      for ((name, decls) in byName) {
        if (decls.size == 1) continue
        val directions = decls.map { it.direction }
        require(directions.none { it == null } && directions.distinct().size == directions.size) {
          "tag '$name' is declared in both '${decls[0].container}' and '${decls[1].container}'. Declare " +
            "it once and use `{ ref: $name, required: <level> }` elsewhere (a ref may override only " +
            "`required`)."
        }
        throw IllegalArgumentException(
          "'$name' is declared once per direction (${directions.joinToString { it!!.yamlKey }}), so it " +
            "names a different thing on spans of each direction. Declare each meaning once in the " +
            "top-level `concepts:` section, with '$name' as its Datadog name, for example\n" +
            "  concepts:\n" +
            "    - { concept: <id>, dd-name: $name, otel-name: <otel name> }\n" +
            "and use `{ concept-ref: <id> }` where '$name' was declared, once per meaning."
        )
      }
      return byName.keys
    }

    private fun requireDeclared(names: Set<String>, refs: List<Ref>, container: String) {
      for (r in refs) {
        require(r.identity.ddName in names) { "'$container' refs undeclared tag '${r.identity.ddName}'" }
      }
    }

    /**
     * Checks where `span-kind-neutral` is required and where it is allowed. A rename on a concrete
     * span type without a `span-kind` requires it, because nothing scopes that rename to a
     * direction. The flag itself requires a rename to apply to.
     */
    private fun validateOtelNameScope(
      spanTypes: Map<String, SpanType>,
      mixins: Map<String, Mixin>,
      traceLevel: List<Tag>,
    ) {
      val all = traceLevel + spanTypes.values.flatMap { it.tags } + mixins.values.flatMap { it.tags }
      for (t in all) {
        require(!t.spanKindNeutral || t.otelName != null) {
          "tag '${t.name}' sets span-kind-neutral without an otel-name"
        }
      }
      for (st in spanTypes.values.filter { !it.abstract && directionOf(spanTypes, it) == null }) {
        for (t in st.tags) {
          require(t.otelName == null || t.spanKindNeutral) {
            "tag '${t.name}' renames to otel-name '${t.otelName}' on concrete span type '${st.name}', " +
              "which has no span-kind. Declare a span-kind to scope the rename to that direction, declare " +
              "it in a shared scope (an abstract parent or a mixin), or, if '${t.otelName}' means " +
              "'${t.name}' on every span kind, add `span-kind-neutral: true`."
          }
        }
      }
    }

    private fun isRef(m: Map<String, Any?>) = m.containsKey("ref") || m.containsKey("concept-ref")

    /**
     * `{ ref: <dd-name> }` reuses a tag declared elsewhere; `{ concept-ref: <concept> }` reuses a concept
     * from `concepts:`. The two keys are kept apart so a reader knows where to look.
     */
    @Suppress("UNCHECKED_CAST")
    private fun refList(tags: Any?): List<Ref> = (tags as? List<Map<String, Any?>>)
      ?.filter { isRef(it) }
      ?.map { m ->
        val concept = m.containsKey("concept-ref")
        val key = if (concept) "concept-ref" else "ref"
        require(!(concept && m.containsKey("ref"))) { "a tag entry has both ref and concept-ref: $m" }
        val extra = m.keys - setOf(key, "required")
        require(extra.isEmpty()) {
          "$key '${m[key]}' may override only `required`, but also sets $extra; identity " +
            "(type, otel-name) comes from the single declaration"
        }
        val name = m[key]
        require(name is String && name.isNotBlank()) { "$key has no valid tag name: $m" }
        require(m["required"] == null || m["required"] is String) { "$key '$name' required must be a string" }
        Ref(TagIdentity(name), m["required"] as? String, concept)
      } ?: emptyList()

    /** Parses tag declarations; refs are skipped. Only trace-level declarations may set `propagated`. */
    @Suppress("UNCHECKED_CAST")
    private fun tagList(tags: Any?, allowPropagated: Boolean = false): List<Tag> {
      require(tags == null || tags is List<*>) { "tags must be a list of tag declarations" }
      return (tags as? List<*>)?.mapNotNull { entry ->
        require(entry is Map<*, *>) { "tag declaration must be a mapping" }
        val m = entry as Map<String, Any?>
        if (isRef(m)) return@mapNotNull null
        require(!m.containsKey("concept")) {
          "concept '${m["concept"]}' must be declared in the top-level `concepts:` section"
        }
        val name = parseDdName(m)
        require(m["type"] == null || m["type"] is String) { "tag '$name' type must be a string" }
        require(m["required"] == null || m["required"] is String) { "tag '$name' required must be a string" }
        Tag(
          identity = TagIdentity(name),
          type = (m["type"] as? String) ?: "string",
          required = (m["required"] as? String) ?: "optional",
          otelName = parseOtelName(m),
          spanKindNeutral = parseSpanKindNeutral(m),
          role = parseRole(name, m),
          propagated = parsePropagated(name, m, allowPropagated),
          derivedFrom = parseDerivedFrom(name, m),
        )
      } ?: emptyList()
    }

    private val CONCEPT_KEYS = setOf("concept", "type", "required", "dd-name", "otel-name")

    /**
     * One concept: `{ concept: <id>, type: ..., dd-name: <name>, otel-name: <name> }`. The id names
     * one thing on every span; its Datadog and OpenTelemetry names are fixed, and may be shared with
     * other concepts. The span kinds where a shared name means this concept follow from the span
     * types that `concept-ref` it.
     */
    @Suppress("UNCHECKED_CAST")
    private fun parseConcept(m: Map<String, Any?>): Tag {
      val concept = m["concept"]
      require(concept is String && concept.isNotBlank()) { "concept declaration has no valid concept name: $m" }
      require(!m.containsKey("resolves-on")) {
        "concept '$concept' sets resolves-on, but its kinds follow from the span types that concept-ref it"
      }
      val extra = m.keys - CONCEPT_KEYS
      require(extra.isEmpty()) { "concept '$concept' may set only $CONCEPT_KEYS, not $extra" }
      val ddName = m["dd-name"]
      require(ddName is String && ddName.isNotBlank()) { "concept '$concept' needs a dd-name, its Datadog name" }
      val otelName = m["otel-name"]
      require(otelName is String && otelName.isNotBlank()) {
        "concept '$concept' needs an otel-name, its OpenTelemetry name"
      }
      require(m["type"] == null || m["type"] is String) { "concept '$concept' type must be a string" }
      require(m["required"] == null || m["required"] is String) { "concept '$concept' required must be a string" }
      return Tag(
        identity = TagIdentity(concept),
        type = (m["type"] as? String) ?: "string",
        required = (m["required"] as? String) ?: "optional",
        otelName = otelName,
        concept = true,
        datadogName = ddName.takeUnless { it == concept },
      )
    }

    /** A `concept-ref` must name a concept, and a plain `ref` must not. */
    private fun validateRefKinds(conv: TagConventions, refs: List<Ref>) {
      val byIdentity = conv.allDeclaredTags().associateBy { it.identity }
      for (r in refs) {
        val target = byIdentity[r.identity] ?: continue
        if (r.concept) {
          require(target.concept) {
            "concept-ref '${r.identity.ddName}' names a tag, not a concept; use `{ ref: ${r.identity.ddName} }`"
          }
        } else {
          require(!target.concept) {
            "ref '${r.identity.ddName}' names a concept; use `{ concept-ref: ${r.identity.ddName} }`"
          }
        }
      }
    }

    /** Reads the required, nonblank string `dd-name`; invalid values fail generation. */
    private fun parseDdName(m: Map<String, Any?>): String {
      val raw = m["dd-name"]
      require(raw is String && raw.isNotBlank()) { "tag declaration has no valid dd-name: $m" }
      return raw
    }

    private fun parseRole(name: String, m: Map<String, Any?>): Role {
      val raw = m["role"] ?: return Role.TAG
      return requireNotNull(Role.entries.firstOrNull { it.yamlKey == raw }) {
        "tag '$name' has role '$raw', which must be one of ${Role.entries.map { it.yamlKey }}"
      }
    }

    private fun parseDerivedFrom(name: String, m: Map<String, Any?>): String? {
      val raw = m["derived-from"] ?: return null
      require(raw is String && raw.isNotBlank()) { "tag '$name' derived-from must name a tag, not '$raw'" }
      return raw
    }

    private fun parsePropagated(name: String, m: Map<String, Any?>, allowed: Boolean): Boolean {
      val propagated = m["propagated"] ?: return false
      require(propagated is Boolean) { "tag '$name' propagated must be true or false, not '$propagated'" }
      require(!propagated || allowed) {
        "tag '$name' is propagated, but only trace_level tags cross process boundaries with the trace"
      }
      return propagated
    }

    private fun parseSpanKindNeutral(m: Map<String, Any?>): Boolean {
      if (!m.containsKey("span-kind-neutral")) return false
      val raw = m["span-kind-neutral"]
      require(raw is Boolean) { "tag '${m["dd-name"]}' has a non-boolean span-kind-neutral: '$raw'" }
      return raw
    }

    /**
     * Reads `otel-name`: an omitted key or `none` returns null; otherwise returns a nonblank string.
     * Rejects explicit null, blank strings, and non-string values so typos cannot disable a rename.
     */
    private fun parseOtelName(m: Map<String, Any?>): String? {
      if (!m.containsKey("otel-name")) return null // absent => pass-through
      val raw = m["otel-name"]
      require(raw is String && raw.isNotBlank()) {
        "tag '${m["dd-name"]}' has an invalid otel-name: '$raw'. Use a non-empty name, the literal " +
          "`none`, or omit the key entirely for pass-through under the Datadog name. To name each " +
          "direction, declare the tag once per direction in mixins with different span-kinds."
      }
      return raw.takeUnless { it == "none" }
    }
  }
}
