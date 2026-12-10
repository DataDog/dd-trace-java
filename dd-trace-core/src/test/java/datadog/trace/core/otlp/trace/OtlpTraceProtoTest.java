package datadog.trace.core.otlp.trace;

import static datadog.trace.api.KnownTags.HTTP_STATUS_CODE_OTEL_NAME;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_STATUS;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND_CLIENT;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND_CONSUMER;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND_INTERNAL;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND_PRODUCER;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND_SERVER;
import static datadog.trace.core.DDSpanContext.SPAN_SAMPLING_MECHANISM_TAG;
import static datadog.trace.core.otlp.common.OtlpTraceFlags.SAMPLED_TRACE_FLAG;
import static java.util.Arrays.asList;
import static java.util.Arrays.copyOfRange;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;
import datadog.communication.serialization.GrowableBuffer;
import datadog.trace.api.Config;
import datadog.trace.api.DD128bTraceId;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.KnownTagCodec;
import datadog.trace.api.TracePropagationStyle;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.api.sampling.SamplingMechanism;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.SpanAttributes;
import datadog.trace.bootstrap.instrumentation.api.SpanLink;
import datadog.trace.common.writer.LoggingWriter;
import datadog.trace.core.CoreSpan;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.core.otlp.common.OtlpPayload;
import datadog.trace.core.propagation.ExtractedContext;
import datadog.trace.core.propagation.PropagationTags;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.MockedStatic;
import org.msgpack.jackson.dataformat.MessagePackFactory;

/**
 * Tests for {@link OtlpTraceProto} via {@link OtlpTraceProtoCollector#collectTraces}.
 *
 * <p>Each test case builds real {@link DDSpan} instances via a shared {@link CoreTracer}, collects
 * them using {@link OtlpTraceProtoCollector}, drains the resulting chunked payload into a
 * contiguous byte array, and then parses it back using protobuf's {@link CodedInputStream} to
 * verify the wire encoding against the OpenTelemetry trace proto schema.
 *
 * <p>Relevant proto field numbers (from {@code opentelemetry/proto/trace/v1/trace.proto}):
 *
 * <pre>
 *   TracesData      { ResourceSpans resource_spans = 1; }
 *   ResourceSpans   { Resource resource = 1; ScopeSpans scope_spans = 2; }
 *   ScopeSpans      { InstrumentationScope scope = 1; Span spans = 2; string schema_url = 3; }
 *   InstrumentationScope { string name = 1; string version = 2; }
 *   Span            { bytes trace_id = 1; bytes span_id = 2; string trace_state = 3;
 *                     bytes parent_span_id = 4; string name = 5; SpanKind kind = 6;
 *                     fixed64 start_time_unix_nano = 7; fixed64 end_time_unix_nano = 8;
 *                     KeyValue attributes = 9; Link links = 13; Status status = 15;
 *                     fixed32 flags = 16; }
 *   Status          { string message = 2; StatusCode code = 3; }
 *   Link            { bytes trace_id = 1; bytes span_id = 2; string trace_state = 3;
 *                     KeyValue attributes = 4; fixed32 flags = 6; }
 * </pre>
 */
class OtlpTraceProtoTest {

  private static final int INT_VALUE_FIELD = 3;

  static final CoreTracer TRACER = CoreTracer.builder().writer(new LoggingWriter()).build();

  // ── spec classes (test-data descriptors) ──────────────────────────────────

  static final class SpanSpec {
    /** Span resource name → Span.name (proto field 5). */
    final String resourceName;

    /** Passed to {@code startSpan} → attribute "operation.name". */
    final String operationName;

    /** Span type → attribute "span.type". */
    final String spanType;

    /** Span kind tag value; {@code null} → UNSPECIFIED (kind=0). */
    String spanKind;

    /** Start time in microseconds since epoch → start_time_unix_nano = startMicros * 1000. */
    long startMicros;

    /** Finish time in microseconds since epoch → end_time_unix_nano = finishMicros * 1000. */
    long finishMicros;

    /** If true, marks the span as an error → status.code=ERROR(2). */
    boolean error;

    /** Optional error message → status.message; ignored when {@code error} is false. */
    String errorMessage;

    /** Sampling priority to set; 0 = not set explicitly. */
    int samplingPriority;

    /** Override service name; {@code null} → use tracer default. */
    String serviceName;

    /** Additional tags to set on the span, exercising string/long/boolean/double paths. */
    Map<String, Object> extraTags;

    /**
     * If ≥ 0, index into the already-built span list to use as parent; creates a child span. If -1,
     * the span is a root span.
     */
    int parentIndex;

    /**
     * Links to add to this span (one {@link SpanLink} per entry). Each link targets a span that
     * precedes this one in the list. An empty array means no links.
     */
    LinkSpec[] links;

    /** If true, the span is measured (sets the {@code _dd.measured} attribute). */
    boolean measured;

    /** Non-zero HTTP status code to set via {@code setHttpStatusCode}; 0 = not set. */
    int httpStatusCode;

    /**
     * If true, starts the span under a synthetic {@link ExtractedContext} carrying a known 128-bit
     * trace ID, exercising the high-order bytes of {@code writeTraceId}.
     */
    boolean use128BitTraceId;

    /** Trace origin carried in the extracted parent context; {@code null} = no origin. */
    String origin;

    SpanSpec(String resourceName, String operationName, String spanType) {
      this.resourceName = resourceName;
      this.operationName = operationName;
      this.spanType = spanType;
      this.startMicros = BASE_MICROS;
      this.finishMicros = BASE_MICROS + DURATION_MICROS;
      this.parentIndex = -1;
      this.links = new LinkSpec[0];
      this.extraTags = emptyMap();
    }

    SpanSpec spanKind(String kind) {
      this.spanKind = kind;
      return this;
    }

    SpanSpec times(long start, long finish) {
      this.startMicros = start;
      this.finishMicros = finish;
      return this;
    }

    SpanSpec error(String message) {
      this.error = true;
      this.errorMessage = message;
      return this;
    }

    SpanSpec samplingPriority(int priority) {
      this.samplingPriority = priority;
      return this;
    }

    SpanSpec serviceName(String name) {
      this.serviceName = name;
      return this;
    }

    SpanSpec extraTags(Map<String, Object> tags) {
      this.extraTags = tags;
      return this;
    }

    SpanSpec parentIndex(int index) {
      this.parentIndex = index;
      return this;
    }

    SpanSpec links(LinkSpec... links) {
      this.links = links;
      return this;
    }

    SpanSpec measured() {
      this.measured = true;
      return this;
    }

    SpanSpec httpStatusCode(int code) {
      this.httpStatusCode = code;
      return this;
    }

    SpanSpec use128BitTraceId() {
      this.use128BitTraceId = true;
      return this;
    }

    /**
     * Sets the origin propagated via an {@link ExtractedContext} parent so that {@code
     * metadata.getOrigin()} is non-null and the {@code _dd.origin} attribute is written.
     */
    SpanSpec origin(String origin) {
      this.origin = origin;
      return this;
    }
  }

  /**
   * Descriptor for a single span link: target span index, optional attributes, tracestate, and
   * flags.
   */
  static final class LinkSpec {
    final int targetIndex;
    final SpanAttributes attributes;
    final String traceState;
    final byte traceFlags;

    LinkSpec(int targetIndex) {
      this(targetIndex, SpanAttributes.EMPTY, "", SpanLink.DEFAULT_FLAGS);
    }

    LinkSpec(int targetIndex, SpanAttributes attributes) {
      this(targetIndex, attributes, "", SpanLink.DEFAULT_FLAGS);
    }

    LinkSpec(int targetIndex, SpanAttributes attributes, String traceState, byte traceFlags) {
      this.targetIndex = targetIndex;
      this.attributes = attributes;
      this.traceState = traceState;
      this.traceFlags = traceFlags;
    }
  }

  // ── shorthand builders ────────────────────────────────────────────────────

  private static final long BASE_MICROS = 1_700_000_000_000_000L;
  private static final long DURATION_MICROS = 500_000L; // 500 ms

  /**
   * A known 128-bit trace ID used by {@link SpanSpec#use128BitTraceId} test cases. High-order bits
   * are non-zero so the test can assert the proto encodes them correctly.
   */
  static final DD128bTraceId TRACE_ID_128BIT =
      DD128bTraceId.from(0x0123456789abcdefL, 0xfedcba9876543210L);

  private static SpanSpec span(String resourceName, String operationName, String spanType) {
    return new SpanSpec(resourceName, operationName, spanType);
  }

  private static SpanSpec kindSpan(String resourceName, String kind) {
    return span(resourceName, "op." + kind, "web").spanKind(kind);
  }

  private static SpanSpec sampledSpan(String resourceName) {
    return span(resourceName, "op.sampled", "web").samplingPriority(PrioritySampling.USER_KEEP);
  }

  private static SpanSpec errorSpan(String resourceName, String errorMessage) {
    return span(resourceName, "op.error", "web").error(errorMessage);
  }

  private static SpanSpec taggedSpan(String resourceName, Map<String, Object> extraTags) {
    return span(resourceName, "op.tagged", "web").extraTags(extraTags);
  }

  private static SpanSpec childSpan(String resourceName, int parentIndex) {
    return span(resourceName, "op.child", "web")
        .times(BASE_MICROS + 10_000, BASE_MICROS + DURATION_MICROS - 10_000)
        .parentIndex(parentIndex);
  }

  private static SpanSpec serviceSpan(String resourceName, String serviceName) {
    return span(resourceName, "op.service", "web").serviceName(serviceName);
  }

  /** A span with {@link SpanLink}s pointing to the spans at the given {@code targetIndices}. */
  private static SpanSpec linkedSpan(String resourceName, int... targetIndices) {
    LinkSpec[] links = new LinkSpec[targetIndices.length];
    for (int i = 0; i < targetIndices.length; i++) {
      links[i] = new LinkSpec(targetIndices[i]);
    }
    return span(resourceName, "op.linked", "web").links(links);
  }

  /**
   * A span with one {@link SpanLink} pointing to the span at {@code targetIndex}, carrying the
   * given {@link SpanAttributes}.
   */
  private static SpanSpec linkedSpanWithAttrs(
      String resourceName, int targetIndex, SpanAttributes attributes) {
    return span(resourceName, "op.linked", "web").links(new LinkSpec(targetIndex, attributes));
  }

  /** A span with one {@link SpanLink} carrying the given W3C tracestate string. */
  private static SpanSpec linkedSpanWithTracestate(
      String resourceName, int targetIndex, String traceState) {
    return span(resourceName, "op.linked", "web")
        .links(new LinkSpec(targetIndex, SpanAttributes.EMPTY, traceState, SpanLink.DEFAULT_FLAGS));
  }

  /** A span with one {@link SpanLink} carrying the given trace flags. */
  private static SpanSpec linkedSpanWithFlags(
      String resourceName, int targetIndex, byte traceFlags) {
    return span(resourceName, "op.linked", "web")
        .links(new LinkSpec(targetIndex, SpanAttributes.EMPTY, "", traceFlags));
  }

  private static Map<String, Object> tags(Object... keyValues) {
    Map<String, Object> map = new HashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      map.put((String) keyValues[i], keyValues[i + 1]);
    }
    return map;
  }

  // ── test cases ─────────────────────────────────────────────────────────────

  static Stream<Arguments> cases() {
    return Stream.of(
        // ── empty ─────────────────────────────────────────────────────────────
        Arguments.of("empty — no spans produces empty payload", emptyList()),

        // ── span kinds ────────────────────────────────────────────────────────
        Arguments.of(
            "minimal span — default UNSPECIFIED kind",
            asList(span("GET /api/users", "servlet.request", "web"))),

        // ── null span type — regression: must not NPE, span.type attribute omitted ─
        Arguments.of(
            "null span type — span.type attribute omitted, no NPE",
            asList(span("GET /api/users", "servlet.request", null))),
        Arguments.of("internal span kind", asList(kindSpan("GET /api/users", SPAN_KIND_INTERNAL))),
        Arguments.of("server span kind", asList(kindSpan("GET /api/users", SPAN_KIND_SERVER))),
        Arguments.of("client span kind", asList(kindSpan("redis.get", SPAN_KIND_CLIENT))),
        Arguments.of("producer span kind", asList(kindSpan("kafka.produce", SPAN_KIND_PRODUCER))),
        Arguments.of("consumer span kind", asList(kindSpan("kafka.consume", SPAN_KIND_CONSUMER))),

        // ── sampling flags ────────────────────────────────────────────────────
        Arguments.of(
            "sampled span — SAMPLED flag set in flags field", asList(sampledSpan("GET /health"))),

        // ── error status ──────────────────────────────────────────────────────
        Arguments.of(
            "error span — status.code=ERROR, no message",
            asList(errorSpan("POST /api/data", null))),
        Arguments.of(
            "error span with message — status.message set",
            asList(errorSpan("POST /api/data", "NullPointerException: value was null"))),

        // ── tag types ─────────────────────────────────────────────────────────
        Arguments.of(
            "span with string tag", asList(taggedSpan("tagged.op", tags("http.method", "GET")))),
        Arguments.of(
            "server query uses the configured namespace",
            asList(
                kindSpan("GET /api/users", SPAN_KIND_SERVER)
                    .extraTags(tags("http.query.string", "view=full")))),
        Arguments.of(
            "span with long tag", asList(taggedSpan("tagged.op", tags("http.status_code", 200L)))),
        Arguments.of(
            "span with boolean tag",
            asList(taggedSpan("tagged.op", tags("http.ssl", Boolean.TRUE)))),
        Arguments.of(
            "span with double tag",
            asList(taggedSpan("tagged.op", tags("net.bytes_sent", 1024.5)))),
        Arguments.of(
            "span with multiple mixed tag types",
            asList(
                taggedSpan(
                    "multi.tagged",
                    tags(
                        "http.method",
                        "POST",
                        "http.status_code",
                        201L,
                        "http.ssl",
                        Boolean.FALSE,
                        "latency.ms",
                        3.14)))),

        // ── parent–child relationship ─────────────────────────────────────────
        Arguments.of(
            "child span — parent_span_id must be set",
            asList(span("parent.op", "parent.op", "web"), childSpan("child.op", 0))),

        // ── custom service name ───────────────────────────────────────────────
        Arguments.of(
            "span with different service name — service.name attribute written",
            asList(serviceSpan("GET /users", "my-custom-service"))),

        // ── span links ────────────────────────────────────────────────────────
        Arguments.of(
            "span with one link — link encodes target trace_id and span_id",
            asList(span("anchor.op", "anchor.op", "web"), linkedSpan("linked.op", 0))),
        Arguments.of(
            "span with multiple links to different spans",
            asList(
                span("target.a", "op.a", "web"),
                span("target.b", "op.b", "web"),
                linkedSpan("multi.linked", 0, 1))),
        Arguments.of(
            "span link with attributes — link attributes written to proto",
            asList(
                span("anchor.op", "anchor.op", "web"),
                linkedSpanWithAttrs(
                    "attr.linked",
                    0,
                    SpanAttributes.builder().put("link.source", "test").build()))),
        Arguments.of(
            "span link with tracestate — Link.trace_state field written",
            asList(
                span("anchor.op", "anchor.op", "web"),
                linkedSpanWithTracestate("tracestate.linked", 0, "vendor=abc;p=123"))),
        Arguments.of(
            "span link with non-default flags — extra flag bit preserved alongside SAMPLED",
            asList(
                span("anchor.op", "anchor.op", "web"),
                linkedSpanWithFlags("flags.linked", 0, (byte) 0x02))),
        Arguments.of(
            "span link with high-bit flags — flags written as unsigned byte, not sign-extended",
            asList(
                span("anchor.op", "anchor.op", "web"),
                linkedSpanWithFlags("flags.highbit.linked", 0, (byte) 0x82))),

        // ── metadata paths ────────────────────────────────────────────────────
        Arguments.of(
            "measured span — _dd.measured attribute written",
            asList(span("measured.op", "op.measured", "web").measured())),
        Arguments.of(
            "span with http status code — http.status_code written via setHttpStatusCode",
            asList(span("GET /resource", "servlet.request", "web").httpStatusCode(404))),
        Arguments.of(
            "span with origin — _dd.origin attribute written",
            asList(span("GET /api", "servlet.request", "web").origin("rum"))),
        Arguments.of(
            "span with 128-bit trace ID — high-order trace_id bytes non-zero",
            asList(span("GET /api", "servlet.request", "web").use128BitTraceId())),

        // ── multiple spans in one payload ─────────────────────────────────────
        Arguments.of(
            "multiple spans — three spans under the same default scope",
            asList(
                span("first.span", "op.first", "db"),
                span("second.span", "op.second", "web"),
                kindSpan("third.span", SPAN_KIND_SERVER))));
  }

  /**
   * Cartesian product of {@link #cases()} with both settings of the OTel-semantics flag, so every
   * case is verified both with the OpenTelemetry-namespace renames applied and with them off (the
   * default): the rename is opt-in, so both states must serialize correctly.
   */
  @SuppressWarnings("unchecked")
  static Stream<Arguments> casesWithOtelSemantics() {
    return cases()
        .flatMap(args -> {
          Object[] raw = args.get();
          String caseName = (String) raw[0];
          List<SpanSpec> specs = (List<SpanSpec>) raw[1];
          return Stream.of(
              Arguments.of(caseName + " [otel semantics enabled]", specs, true),
              Arguments.of(caseName + " [otel semantics disabled]", specs, false));
        });
  }

  // ── parameterized test ────────────────────────────────────────────────────

  @ParameterizedTest(name = "{0}")
  @MethodSource("casesWithOtelSemantics")
  void testCollectTraces(String caseName, List<SpanSpec> specs, boolean otelSemanticsEnabled)
      throws IOException {
    Config realConfig = Config.get();
    try (MockedStatic<Config> configMock = mockStatic(Config.class)) {
      Config config = mock(Config.class, AdditionalAnswers.delegatesTo(realConfig));
      when(config.isTraceOtelSemanticsEnabled()).thenReturn(otelSemanticsEnabled);
      configMock.when(Config::get).thenReturn(config);

      testCollectTracesImpl(caseName, specs, otelSemanticsEnabled);
    }
  }

  private void testCollectTracesImpl(
      String caseName, List<SpanSpec> specs, boolean otelSemanticsEnabled) throws IOException {
    List<DDSpan> spans = buildSpans(specs);

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(spans);
    OtlpPayload payload = collector.collectTraces();

    if (spans.isEmpty()) {
      assertEquals(0, payload.getContentLength(), "empty span list must produce empty payload");
      return;
    }

    assertTrue(payload.getContentLength() > 0, "non-empty span list must produce bytes");

    // ── parse TracesData ─────────────────────────────────────────────────
    // Full payload encodes a single TracesData.resource_spans entry (field 1, LEN).
    CodedInputStream tracesData = CodedInputStream.newInstance(payload.getContent());
    int tracesTag = tracesData.readTag();
    assertEquals(
        1, WireFormat.getTagFieldNumber(tracesTag), "TracesData.resource_spans is field 1");
    assertEquals(WireFormat.WIRETYPE_LENGTH_DELIMITED, WireFormat.getTagWireType(tracesTag));
    CodedInputStream resourceSpans = tracesData.readBytes().newCodedInput();
    assertTrue(tracesData.isAtEnd(), "expected exactly one ResourceSpans");

    // ── parse ResourceSpans ──────────────────────────────────────────────
    // Fields: resource=1, scope_spans=2
    boolean resourceFound = false;
    CodedInputStream scopeSpans = null;
    while (!resourceSpans.isAtEnd()) {
      int tag = resourceSpans.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 1:
          verifyResource(resourceSpans.readBytes().newCodedInput());
          resourceFound = true;
          break;
        case 2:
          scopeSpans = resourceSpans.readBytes().newCodedInput();
          break;
        default:
          resourceSpans.skipField(tag);
      }
    }
    assertTrue(resourceFound, "Resource must be present in ResourceSpans");
    assertNotNull(scopeSpans, "ScopeSpans must be present in ResourceSpans");

    // ── parse ScopeSpans ─────────────────────────────────────────────────
    // Fields: scope=1, spans=2 (repeated), schema_url=3
    List<byte[]> spanBlobs = new ArrayList<>();
    while (!scopeSpans.isAtEnd()) {
      int tag = scopeSpans.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 1:
          verifyDefaultScope(scopeSpans.readBytes().newCodedInput());
          break;
        case 2:
          spanBlobs.add(scopeSpans.readBytes().toByteArray());
          break;
        default:
          scopeSpans.skipField(tag);
      }
    }
    assertEquals(spans.size(), spanBlobs.size(), "span count mismatch in case: " + caseName);

    // ── verify each span ─────────────────────────────────────────────────
    for (int i = 0; i < spans.size(); i++) {
      verifySpan(
          CodedInputStream.newInstance(spanBlobs.get(i)),
          spans.get(i),
          specs.get(i),
          caseName,
          otelSemanticsEnabled);
    }
  }

  @ParameterizedTest
  @ValueSource(
      longs = {
        Long.MIN_VALUE,
        Short.MIN_VALUE - 1L,
        Short.MIN_VALUE,
        0,
        200,
        Short.MAX_VALUE,
        Short.MAX_VALUE + 1L,
        Long.MAX_VALUE
      })
  void integerHttpStatusesUseIntegerAttributes(long status) throws IOException {
    String spanName = "http.status.integer";
    Config realConfig = Config.get();
    for (boolean otelSemantics : new boolean[] {false, true}) {
      try (MockedStatic<Config> configMock = mockStatic(Config.class)) {
        Config config = mock(Config.class, delegatesTo(realConfig));
        when(config.isTraceOtelSemanticsEnabled()).thenReturn(otelSemantics);
        configMock.when(Config::get).thenReturn(config);
        for (boolean numeric : new boolean[] {false, true}) {
          AgentSpan span = TRACER.startSpan("test", spanName);
          span.setResourceName(spanName);
          if (numeric) {
            span.setTag(HTTP_STATUS, status);
          } else {
            span.setTag(HTTP_STATUS, Long.toString(status));
          }
          span.finish();
          String key = otelSemantics ? HTTP_STATUS_CODE_OTEL_NAME : HTTP_STATUS;
          OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
          collector.addTrace(asList((CoreSpan<?>) span));
          OtlpPayload payload = collector.collectTraces();
          List<String[]> integers =
              parseAttributeListsBySpanName(payload, INT_VALUE_FIELD).get(spanName);
          assertNotNull(integers);
          assertEquals(asList(Long.toString(status)), stringAttributeValues(integers, key));
          List<String[]> strings = parseStringAttributeListsBySpanName(payload).get(spanName);
          assertTrue(stringAttributeValues(strings, key).isEmpty());
        }
      }
    }
  }

  @Test
  void testCollectMultipleTraces() throws IOException {
    // Three independent traces — each root span gets its own auto-generated trace ID.
    List<DDSpan> trace1 =
        buildSpans(asList(span("trace1.root", "op.root", "web"), childSpan("trace1.child", 0)));
    List<DDSpan> trace2 = buildSpans(asList(span("trace2.root", "op.root", "db")));
    List<DDSpan> trace3 =
        buildSpans(
            asList(
                span("trace3.a", "op.a", "web"),
                span("trace3.b", "op.b", "web"),
                span("trace3.c", "op.c", "web")));

    // Sanity: all three traces must have distinct trace IDs.
    DDTraceId traceId1 = trace1.get(0).getTraceId();
    DDTraceId traceId2 = trace2.get(0).getTraceId();
    DDTraceId traceId3 = trace3.get(0).getTraceId();
    assertNotEquals(traceId1, traceId2, "trace IDs must be distinct");
    assertNotEquals(traceId2, traceId3, "trace IDs must be distinct");
    assertNotEquals(traceId1, traceId3, "trace IDs must be distinct");

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(trace1);
    collector.addTrace(trace2);
    collector.addTrace(trace3);
    OtlpPayload payload = collector.collectTraces();

    // Collect all span IDs we expect to find across all three traces.
    Set<Long> expectedSpanIds = new HashSet<>();
    Set<Long> expectedTraceIds = new HashSet<>();
    for (List<DDSpan> trace : asList(trace1, trace2, trace3)) {
      for (DDSpan span : trace) {
        expectedSpanIds.add(span.getSpanId());
        expectedTraceIds.add(span.getTraceId().toLong());
      }
    }
    int totalSpans = trace1.size() + trace2.size() + trace3.size(); // 6

    assertTrue(payload.getContentLength() > 0, "multi-trace payload must be non-empty");

    // Parse TracesData → ResourceSpans → ScopeSpans → extract span_id and trace_id per span.
    CodedInputStream tracesData = CodedInputStream.newInstance(payload.getContent());
    int tracesTag = tracesData.readTag();
    assertEquals(
        1, WireFormat.getTagFieldNumber(tracesTag), "TracesData.resource_spans is field 1");
    assertEquals(WireFormat.WIRETYPE_LENGTH_DELIMITED, WireFormat.getTagWireType(tracesTag));
    CodedInputStream resourceSpans = tracesData.readBytes().newCodedInput();
    assertTrue(tracesData.isAtEnd(), "expected exactly one ResourceSpans");

    CodedInputStream scopeSpans = null;
    while (!resourceSpans.isAtEnd()) {
      int tag = resourceSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 2) {
        scopeSpans = resourceSpans.readBytes().newCodedInput();
      } else {
        resourceSpans.skipField(tag);
      }
    }
    assertNotNull(scopeSpans, "ScopeSpans must be present in ResourceSpans");

    Set<Long> parsedSpanIds = new HashSet<>();
    Set<Long> parsedTraceIds = new HashSet<>();
    while (!scopeSpans.isAtEnd()) {
      int tag = scopeSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 2) {
        CodedInputStream spanData = scopeSpans.readBytes().newCodedInput();
        byte[] parsedTraceId = null;
        byte[] parsedSpanId = null;
        while (!spanData.isAtEnd()) {
          int spanTag = spanData.readTag();
          switch (WireFormat.getTagFieldNumber(spanTag)) {
            case 1:
              parsedTraceId = spanData.readBytes().toByteArray();
              break;
            case 2:
              parsedSpanId = spanData.readBytes().toByteArray();
              break;
            default:
              spanData.skipField(spanTag);
          }
        }
        assertNotNull(parsedSpanId, "span_id must be present in every span");
        assertNotNull(parsedTraceId, "trace_id must be present in every span");
        assertEquals(16, parsedTraceId.length, "trace_id must be 16 bytes");
        assertEquals(8, parsedSpanId.length, "span_id must be 8 bytes");
        parsedSpanIds.add(readBigEndianLong(parsedSpanId));
        // low-order part of traceId occupies parsedTraceId[8..15] (big-endian)
        parsedTraceIds.add(readBigEndianLong(copyOfRange(parsedTraceId, 8, 16)));
      } else {
        scopeSpans.skipField(tag);
      }
    }

    assertEquals(
        totalSpans, parsedSpanIds.size(), "all spans from all traces must appear in payload");
    assertEquals(expectedSpanIds, parsedSpanIds, "span IDs in payload must match those built");
    assertEquals(
        expectedTraceIds.size(),
        parsedTraceIds.size(),
        "payload must contain spans with all three distinct trace IDs");
    assertEquals(totalSpans, payload.getItemCount(), "the payload counts its spans");

    // the count restarts with each collection
    collector.addTrace(trace3);
    assertEquals(3, collector.collectTraces().getItemCount());
  }

  @Test
  void traceStateAndFlagsStayPairedAcrossSamplingDecisions() throws IOException {
    EncodedSamplingState localFallback = exportSamplingState(localProbabilitySpan(1.0, true));
    assertTrue(localFallback.traceState.matches("ot=rv:[0-9a-f]{14};th:0"));
    assertEquals(SAMPLED_TRACE_FLAG, localFallback.flags);

    EncodedSamplingState inherited = exportSamplingState(inheritedSamplingSpan());
    assertEquals("dd=s:1,ot=rv:ef284ace7a91e1;th:8,vendor=state", inherited.traceState);
    assertEquals(SAMPLED_TRACE_FLAG, inherited.flags);

    EncodedSamplingState probabilityDrop = exportSamplingState(localProbabilitySpan(0.0, false));
    assertTrue(probabilityDrop.traceState.matches("ot=rv:[0-9a-f]{14};th:ffffffffffffff"));
    assertEquals(0, probabilityDrop.flags);

    DDSpan limiterDrop = localSamplingSpan();
    limiterDrop
        .spanContext()
        .getPropagationTags()
        .tryUpdateProbabilitySamplingDecision(
            PrioritySampling.SAMPLER_DROP,
            SamplingMechanism.AGENT_RATE,
            1.0,
            true,
            limiterDrop.getTraceId().toLong(),
            true);
    EncodedSamplingState limiter = exportSamplingState(limiterDrop);
    assertNull(limiter.traceState);
    assertEquals(0, limiter.flags);

    DDSpan nonProbabilityKeep = localProbabilitySpan(0.0, false);
    nonProbabilityKeep.spanContext().getPropagationTags().forceKeep(SamplingMechanism.MANUAL);
    EncodedSamplingState nonProbability = exportSamplingState(nonProbabilityKeep);
    assertNull(nonProbability.traceState);
    assertEquals(SAMPLED_TRACE_FLAG, nonProbability.flags);
  }

  @ParameterizedTest
  @ValueSource(ints = {1024, 128 * 1024})
  void payloadBoundaryReleasesOnlyOversizedSpanStorage(int reportSize) throws Exception {
    DDSpan report = (DDSpan) TRACER.startSpan("test", "reports");
    report.setResourceName("reports");
    report.setMetaStruct("ai_guard", singletonMap("content", new byte[reportSize]));
    report.finish();
    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList(report));
    collector.addTrace(buildSpans(asList(span("next", "next", "web"))));
    Field scratch = OtlpTraceProtoCollector.class.getDeclaredField("buf");
    scratch.setAccessible(true);
    GrowableBuffer buffer = (GrowableBuffer) scratch.get(collector);
    int expandedCapacity = buffer.capacity();
    assertTrue(expandedCapacity >= reportSize);
    assertEquals(2, parseStringAttributeListsBySpanName(collector.collectTraces()).size());
    assertEquals(reportSize > 64 * 1024 ? 512 : expandedCapacity, buffer.capacity());
    collector.addTrace(buildSpans(asList(span("small", "small", "web"))));
    assertTrue(parseStringAttributeListsBySpanName(collector.collectTraces()).containsKey("small"));
  }

  @Test
  void metaStructReportsAreExportedAsMessagePackBytes() throws IOException {
    DDSpan span = (DDSpan) TRACER.startSpan("test", "reports");
    span.setResourceName("reports");
    String appsec = "{\"triggers\":[]}";
    String iast = "{\"vulnerabilities\":[]}";
    span.setTag("_dd.appsec.json", appsec);
    span.setTag("_dd.iast.json", iast);
    Map<String, Object> reports = new LinkedHashMap<>();
    reports.put("_dd.stack", singletonMap("exploit", asList(singletonMap("id", "stack-1"))));
    reports.put("ai_guard", singletonMap("messages", asList(singletonMap("content", "hello"))));
    reports.forEach(span::setMetaStruct);
    span.setMetaStruct("bad.report", singletonMap(1, "invalid map key"));
    span.finish();

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList(span));
    OtlpPayload payload = collector.collectTraces();
    List<String[]> attributes = parseAttributeListsBySpanName(payload, 7).get("reports");
    ObjectMapper messagePack = new ObjectMapper(new MessagePackFactory());
    for (Map.Entry<String, Object> report : reports.entrySet()) {
      List<String> values = stringAttributeValues(attributes, report.getKey());
      assertEquals(1, values.size());
      assertEquals(
          report.getValue(),
          messagePack.readValue(Base64.getDecoder().decode(values.get(0)), Map.class));
    }
    List<String[]> strings = parseAttributeListsBySpanName(payload, 1).get("reports");
    assertEquals(asList(appsec), stringAttributeValues(strings, "_dd.appsec.json"));
    assertEquals(asList(iast), stringAttributeValues(strings, "_dd.iast.json"));
    assertTrue(stringAttributeValues(attributes, "appsec").isEmpty());
    assertTrue(stringAttributeValues(attributes, "iast").isEmpty());
  }

  @Test
  void poisonedSpanResetsCollectorForNextTrace() {
    // mid-trace exception (e.g. from a malformed span) must not leave partial state behind
    DDSpan realSpan = buildSpans(asList(span("first.span", "op.first", "web"))).get(0);

    CoreSpan<?> poison = mock(CoreSpan.class);
    when(poison.samplingPriority()).thenReturn(1);
    when(poison.getTraceId()).thenThrow(new RuntimeException("boom"));

    List<CoreSpan<?>> poisonedTrace = new ArrayList<>();
    poisonedTrace.add(poison);
    poisonedTrace.add(realSpan);

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    assertThrows(RuntimeException.class, () -> collector.addTrace(poisonedTrace));

    // a normal trace collected afterwards must not see any leftover state from the poisoned one
    List<DDSpan> normalTrace = buildSpans(asList(span("normal.op", "op.normal", "web")));
    collector.addTrace(normalTrace);
    OtlpPayload payload = collector.collectTraces();

    assertTrue(payload.getContentLength() > 0, "normal trace after reset must still export");
  }

  @Test
  void propagationTagsAreWrittenOncePerTraceOnTheSpanSelectedForSamplingTags() throws IOException {
    AgentSpan root = startRootWithPropagationTags("root.op");
    AgentSpan child = startChild(root, "child.op");
    child.finish();
    root.finish();

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList((CoreSpan<?>) root, (CoreSpan<?>) child));
    Map<String, List<String[]>> attributesBySpan =
        parseStringAttributeListsBySpanName(collector.collectTraces());

    // the payload buffer is prepending, so the collector selects the first exported span
    assertEquals(asList("root.op", "child.op"), new ArrayList<>(attributesBySpan.keySet()));
    assertPropagationTagsOnlyOn(attributesBySpan, "root.op", "root.op", "child.op");
  }

  @Test
  void partialFlushWithoutTheLocalRootStillCarriesPropagationTags() throws IOException {
    AgentSpan root = startRootWithPropagationTags("root.op");
    AgentSpan first = startChild(root, "first.child");
    AgentSpan second = startChild(root, "second.child");
    first.finish();
    second.finish();

    // a partial flush exports finished children while the local root is still open
    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList((CoreSpan<?>) first, (CoreSpan<?>) second));
    Map<String, List<String[]>> attributesBySpan =
        parseStringAttributeListsBySpanName(collector.collectTraces());
    root.finish();

    assertEquals(asList("first.child", "second.child"), new ArrayList<>(attributesBySpan.keySet()));
    assertPropagationTagsOnlyOn(attributesBySpan, "first.child", "first.child", "second.child");
  }

  @Test
  void propagationTagsAreWrittenOnceForEachTraceInThePayload() throws IOException {
    AgentSpan rootA = startRootWithPropagationTags("a.root");
    AgentSpan childA = startChild(rootA, "a.child");
    AgentSpan rootB = startRootWithPropagationTags("b.root");
    AgentSpan firstB = startChild(rootB, "b.first");
    AgentSpan secondB = startChild(rootB, "b.second");
    AgentSpan rootC = startRootWithPropagationTags("c.root");
    assertNotEquals(rootA.getTraceId(), rootB.getTraceId(), "trace IDs must be distinct");
    assertNotEquals(rootB.getTraceId(), rootC.getTraceId(), "trace IDs must be distinct");
    childA.finish();
    rootA.finish();
    firstB.finish();
    secondB.finish();
    rootC.finish();

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList((CoreSpan<?>) rootA, (CoreSpan<?>) childA));
    // partial flush of trace B, without its local root
    collector.addTrace(asList((CoreSpan<?>) firstB, (CoreSpan<?>) secondB));
    collector.addTrace(asList((CoreSpan<?>) rootC));
    Map<String, List<String[]>> attributesBySpan =
        parseStringAttributeListsBySpanName(collector.collectTraces());
    rootB.finish();

    assertEquals(5, attributesBySpan.size(), "all spans must be exported");
    assertPropagationTagsOnlyOn(attributesBySpan, "a.root", "a.root", "a.child");
    assertPropagationTagsOnlyOn(attributesBySpan, "b.first", "b.first", "b.second");
    assertPropagationTagsOnlyOn(attributesBySpan, "c.root", "c.root");
  }

  /** Starts a local root span with a probability sampling decision and a baggage item. */
  private static AgentSpan startRootWithPropagationTags(String resourceName) {
    AgentSpan root = TRACER.startSpan("test", "op.root");
    root.setResourceName(resourceName);
    // 128-bit trace ids are on by default, so the root carries a _dd.p.tid propagation tag
    assertNotEquals(0, root.getTraceId().toHighOrderLong());
    ((DDSpan) root)
        .spanContext()
        .getPropagationTags()
        .tryUpdateProbabilitySamplingDecision(
            PrioritySampling.USER_KEEP,
            SamplingMechanism.REMOTE_USER_RULE,
            0.5,
            false,
            root.getTraceId().toLong(),
            true);
    root.setBaggageItem("baggage.key", "baggage.value");
    return root;
  }

  private static AgentSpan startChild(AgentSpan parent, String resourceName) {
    AgentSpan child = TRACER.startSpan("test", "op.child", parent.spanContext());
    child.setResourceName(resourceName);
    return child;
  }

  /**
   * Asserts that, among the exported spans of one trace, only {@code carrier} has the root
   * propagation tags (once each), and that every span keeps its baggage.
   */
  private static void assertPropagationTagsOnlyOn(
      Map<String, List<String[]>> attributesBySpan, String carrier, String... traceSpans) {
    for (String spanName : traceSpans) {
      List<String[]> attributes = attributesBySpan.get(spanName);
      assertNotNull(attributes, spanName + " must be exported");
      if (spanName.equals(carrier)) {
        assertEquals(asList("-11"), stringAttributeValues(attributes, "_dd.p.dm"), spanName);
        assertEquals(asList("0.5"), stringAttributeValues(attributes, "_dd.p.ksr"), spanName);
        // the OTLP traceId already carries the upper 64 bits
        assertEquals(
            emptyList(), stringAttributeValues(attributes, "_dd.p.tid"), "_dd.p.tid not exported");
      } else {
        for (String[] attribute : attributes) {
          assertFalse(
              attribute[0].startsWith("_dd.p."), spanName + " must not carry " + attribute[0]);
        }
      }
      assertEquals(asList("baggage.value"), stringAttributeValues(attributes, "baggage.key"));
    }
  }

  @Test
  void baggageDoesNotDuplicateDirectlyWrittenAttributes() throws IOException {
    AgentSpan span = TRACER.startSpan("test", "op.direct");
    span.setResourceName("direct.op");
    span.setBaggageItem("resource.name", "baggage.resource");
    span.setBaggageItem("operation.name", "baggage.operation");
    span.setBaggageItem("thread.name", "baggage.thread");
    span.finish();

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList((CoreSpan<?>) span));
    List<String[]> attributes =
        parseStringAttributeListsBySpanName(collector.collectTraces()).get("direct.op");
    assertNotNull(attributes, "span must be exported");

    // each key must appear once, with the span's own value
    assertEquals(asList("direct.op"), stringAttributeValues(attributes, "resource.name"));
    assertEquals(asList("op.direct"), stringAttributeValues(attributes, "operation.name"));
    assertEquals(
        asList(Thread.currentThread().getName()), stringAttributeValues(attributes, "thread.name"));
  }

  @ParameterizedTest(name = "{0} {1} -> {2}")
  @CsvSource({
    "client, peer.hostname, server.address",
    "server, http.hostname, server.address",
    "server, network.client.ip, network.peer.address"
  })
  void baggageDoesNotDuplicateDirectionScopedAttributes(String kind, String tag, String otelName)
      throws IOException {
    List<String[]> attributes = exportWithDirectionalBaggage(true, kind, tag, otelName);

    // the tag is exported under its direction-specific name, once, with the span's own value
    assertEquals(asList("span.value"), stringAttributeValues(attributes, otelName));
    assertTrue(stringAttributeValues(attributes, tag).isEmpty(), "expected no " + tag);
  }

  @Test
  void baggageIsKeptWhenOtelSemanticsDisabled() throws IOException {
    // without the rename the tag keeps its Datadog name, so the baggage key is distinct
    List<String[]> attributes =
        exportWithDirectionalBaggage(false, "client", "peer.hostname", "server.address");

    assertEquals(asList("span.value"), stringAttributeValues(attributes, "peer.hostname"));
    assertEquals(asList("baggage.value"), stringAttributeValues(attributes, "server.address"));
  }

  @ParameterizedTest(name = "otel semantics {0}, baggage {1}")
  @CsvSource({
    "false, http.request.method, span.value, baggage.value",
    "true, http.request.method, '', span.value",
    "true, http.method, baggage.value, span.value"
  })
  void baggageIsSkippedOnlyWhenATagIsExportedUnderTheSameKey(
      boolean otelSemantics, String baggageKey, String httpMethod, String httpRequestMethod)
      throws IOException {
    // http.method and http.request.method are aliases of one tag: lookups by either name find it,
    // but only one of them is exported, so baggage under the other name must be kept
    List<String[]> attributes =
        exportWithDirectionalBaggage(otelSemantics, "server", "http.method", baggageKey);

    assertEquals(expectedValues(httpMethod), stringAttributeValues(attributes, "http.method"));
    assertEquals(
        expectedValues(httpRequestMethod),
        stringAttributeValues(attributes, "http.request.method"));
  }

  private static List<String> expectedValues(String value) {
    return value == null || value.isEmpty() ? new ArrayList<>() : asList(value);
  }

  private static List<String[]> exportWithDirectionalBaggage(
      boolean otelSemanticsEnabled, String kind, String tag, String baggageKey) throws IOException {
    Config realConfig = Config.get();
    try (MockedStatic<Config> configMock = mockStatic(Config.class)) {
      Config config = mock(Config.class, AdditionalAnswers.delegatesTo(realConfig));
      when(config.isTraceOtelSemanticsEnabled()).thenReturn(otelSemanticsEnabled);
      configMock.when(Config::get).thenReturn(config);

      AgentSpan span = TRACER.startSpan("test", "op.directionalBaggage");
      span.setResourceName("directional.baggage");
      span.setTag(SPAN_KIND, kind);
      span.setTag(tag, "span.value");
      span.setBaggageItem(baggageKey, "baggage.value");
      span.finish();

      OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
      collector.addTrace(asList((CoreSpan<?>) span));
      List<String[]> attributes =
          parseStringAttributeListsBySpanName(collector.collectTraces()).get("directional.baggage");
      assertNotNull(attributes, "span must be exported");
      return attributes;
    }
  }

  /** Returns the values of every attribute with the given key, keeping duplicates. */
  private static List<String> stringAttributeValues(List<String[]> attributes, String key) {
    List<String> values = new ArrayList<>();
    for (String[] attribute : attributes) {
      if (key.equals(attribute[0])) {
        values.add(attribute[1]);
      }
    }
    return values;
  }

  /**
   * Maps each span name, in wire order, to its raw string-valued attributes, as {key, value} pairs
   * keeping their order and duplicate keys.
   */
  private static Map<String, List<String[]>> parseStringAttributeListsBySpanName(
      OtlpPayload payload) throws IOException {
    return parseAttributeListsBySpanName(payload, 1);
  }

  private static Map<String, List<String[]>> parseAttributeListsBySpanName(
      OtlpPayload payload, int valueField) throws IOException {
    CodedInputStream tracesData = CodedInputStream.newInstance(payload.getContent());
    tracesData.readTag(); // field 1: TracesData.resource_spans
    CodedInputStream resourceSpans = tracesData.readBytes().newCodedInput();
    Map<String, List<String[]>> result = new LinkedHashMap<>();
    while (!resourceSpans.isAtEnd()) {
      int tag = resourceSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) != 2) {
        resourceSpans.skipField(tag);
        continue;
      }
      CodedInputStream scopeSpans = resourceSpans.readBytes().newCodedInput();
      while (!scopeSpans.isAtEnd()) {
        int scopeTag = scopeSpans.readTag();
        if (WireFormat.getTagFieldNumber(scopeTag) != 2) {
          scopeSpans.skipField(scopeTag);
          continue;
        }
        CodedInputStream spanData = scopeSpans.readBytes().newCodedInput();
        String name = null;
        List<String[]> attributes = new ArrayList<>();
        while (!spanData.isAtEnd()) {
          int spanTag = spanData.readTag();
          switch (WireFormat.getTagFieldNumber(spanTag)) {
            case 5:
              name = spanData.readString();
              break;
            case 9:
              String[] attribute = readKeyValue(spanData.readBytes().newCodedInput(), valueField);
              if (attribute != null) {
                attributes.add(attribute);
              }
              break;
            default:
              spanData.skipField(spanTag);
          }
        }
        result.put(name, attributes);
      }
    }
    return result;
  }

  /** Reads string, signed-integer or base64-encoded byte attributes, keeping duplicates. */
  private static String[] readKeyValue(CodedInputStream keyValue, int valueField)
      throws IOException {
    String key = null;
    String value = null;
    while (!keyValue.isAtEnd()) {
      int tag = keyValue.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 1:
          key = keyValue.readString();
          break;
        case 2:
          CodedInputStream anyValue = keyValue.readBytes().newCodedInput();
          while (!anyValue.isAtEnd()) {
            int valueTag = anyValue.readTag();
            if (WireFormat.getTagFieldNumber(valueTag) == valueField) {
              if (valueField == INT_VALUE_FIELD) {
                value = Long.toString(anyValue.readInt64());
              } else {
                value =
                    valueField == 7
                        ? Base64.getEncoder().encodeToString(anyValue.readByteArray())
                        : anyValue.readString();
              }
            } else {
              anyValue.skipField(valueTag);
            }
          }
          break;
        default:
          keyValue.skipField(tag);
      }
    }
    return key != null && value != null ? new String[] {key, value} : null;
  }

  @Test
  void testSpanOrderInTracePreserved() throws IOException {
    // Verifies that spans appear in the payload with the same order as the original trace
    List<DDSpan> spans =
        buildSpans(
            asList(
                span("first.span", "op.first", "web"),
                span("second.span", "op.second", "web"),
                span("third.span", "op.third", "web")));

    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(spans);
    OtlpPayload payload = collector.collectTraces();

    assertEquals(
        asList("first.span", "second.span", "third.span"),
        parseSpanNamesFromPayload(payload),
        "spans must appear in trace order in the payload");
  }

  private static List<String> parseSpanNamesFromPayload(OtlpPayload payload) throws IOException {
    CodedInputStream tracesData = CodedInputStream.newInstance(payload.getContent());
    tracesData.readTag(); // field 1: TracesData.resource_spans
    CodedInputStream resourceSpans = tracesData.readBytes().newCodedInput();

    CodedInputStream scopeSpans = null;
    while (!resourceSpans.isAtEnd()) {
      int tag = resourceSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 2) {
        scopeSpans = resourceSpans.readBytes().newCodedInput();
      } else {
        resourceSpans.skipField(tag);
      }
    }
    assertNotNull(scopeSpans, "ScopeSpans must be present in ResourceSpans");

    List<String> names = new ArrayList<>();
    while (!scopeSpans.isAtEnd()) {
      int tag = scopeSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 2) {
        CodedInputStream spanData = scopeSpans.readBytes().newCodedInput();
        String name = null;
        while (!spanData.isAtEnd()) {
          int spanTag = spanData.readTag();
          if (WireFormat.getTagFieldNumber(spanTag) == 5) {
            name = spanData.readString();
            break;
          } else {
            spanData.skipField(spanTag);
          }
        }
        names.add(name);
      } else {
        scopeSpans.skipField(tag);
      }
    }
    return names;
  }

  private static DDSpan localSamplingSpan() {
    AgentSpan span = TRACER.startSpan("test", "op.sampling");
    span.setResourceName("op.sampling");
    return (DDSpan) span;
  }

  private static DDSpan localProbabilitySpan(double rate, boolean sampled) {
    DDSpan span = localSamplingSpan();
    span.spanContext()
        .getPropagationTags()
        .tryUpdateProbabilitySamplingDecision(
            sampled ? PrioritySampling.SAMPLER_KEEP : PrioritySampling.SAMPLER_DROP,
            SamplingMechanism.AGENT_RATE,
            rate,
            false,
            span.getTraceId().toLong(),
            true);
    return span;
  }

  private static DDSpan inheritedSamplingSpan() {
    PropagationTags propagationTags =
        PropagationTags.factory()
            .fromHeaderValue(
                PropagationTags.HeaderType.W3C, "dd=s:1,vendor=state,ot=rv:ef284ace7a91e1;th:8");
    ExtractedContext parent =
        new ExtractedContext(
            DDTraceId.ONE,
            0L,
            PrioritySampling.SAMPLER_KEEP,
            null,
            propagationTags,
            TracePropagationStyle.TRACECONTEXT);
    AgentSpan span = TRACER.startSpan("test", "op.inherited", parent);
    span.setResourceName("op.inherited");
    return (DDSpan) span;
  }

  private static EncodedSamplingState exportSamplingState(DDSpan span) throws IOException {
    if (span.getSamplingPriority() <= 0) {
      span.setTag(SPAN_SAMPLING_MECHANISM_TAG, SamplingMechanism.SPAN_SAMPLING_RATE);
    }
    span.finish();
    OtlpTraceProtoCollector collector = new OtlpTraceProtoCollector();
    collector.addTrace(asList((CoreSpan<?>) span));
    return parseOnlySpanSamplingState(collector.collectTraces());
  }

  private static EncodedSamplingState parseOnlySpanSamplingState(OtlpPayload payload)
      throws IOException {
    CodedInputStream tracesData = CodedInputStream.newInstance(payload.getContent());
    tracesData.readTag();
    CodedInputStream resourceSpans = tracesData.readBytes().newCodedInput();
    CodedInputStream scopeSpans = null;
    while (!resourceSpans.isAtEnd()) {
      int tag = resourceSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 2) {
        scopeSpans = resourceSpans.readBytes().newCodedInput();
      } else {
        resourceSpans.skipField(tag);
      }
    }
    assertNotNull(scopeSpans);

    CodedInputStream spanData = null;
    while (!scopeSpans.isAtEnd()) {
      int tag = scopeSpans.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 2) {
        spanData = scopeSpans.readBytes().newCodedInput();
        break;
      }
      scopeSpans.skipField(tag);
    }
    assertNotNull(spanData);

    String traceState = null;
    int flags = 0;
    while (!spanData.isAtEnd()) {
      int tag = spanData.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 3:
          traceState = spanData.readString();
          break;
        case 16:
          flags = spanData.readFixed32();
          break;
        default:
          spanData.skipField(tag);
      }
    }
    return new EncodedSamplingState(traceState, flags);
  }

  private static final class EncodedSamplingState {
    private final String traceState;
    private final int flags;

    private EncodedSamplingState(String traceState, int flags) {
      this.traceState = traceState;
      this.flags = flags;
    }
  }

  // ── span construction ─────────────────────────────────────────────────────

  /** Builds {@link DDSpan} instances from the given specs, collecting them in order. */
  private static List<DDSpan> buildSpans(List<SpanSpec> specs) {
    List<DDSpan> spans = new ArrayList<>(specs.size());
    for (SpanSpec spec : specs) {
      AgentSpan agentSpan;
      if (spec.use128BitTraceId) {
        ExtractedContext parent128 =
            new ExtractedContext(
                TRACE_ID_128BIT,
                0L,
                PrioritySampling.UNSET,
                null,
                PropagationTags.factory().empty(),
                TracePropagationStyle.DATADOG);
        agentSpan = TRACER.startSpan("test", spec.operationName, parent128, spec.startMicros);
      } else if (spec.origin != null) {
        ExtractedContext parentWithOrigin =
            new ExtractedContext(
                DDTraceId.ONE,
                0L,
                PrioritySampling.UNSET,
                spec.origin,
                PropagationTags.factory().empty(),
                TracePropagationStyle.DATADOG);
        agentSpan =
            TRACER.startSpan("test", spec.operationName, parentWithOrigin, spec.startMicros);
      } else if (spec.parentIndex >= 0) {
        agentSpan =
            TRACER.startSpan(
                "test",
                spec.operationName,
                spans.get(spec.parentIndex).spanContext(),
                spec.startMicros);
      } else {
        agentSpan = TRACER.startSpan("test", spec.operationName, spec.startMicros);
      }

      agentSpan.setResourceName(spec.resourceName);
      agentSpan.setSpanType(spec.spanType);

      if (spec.spanKind != null) {
        agentSpan.setTag(SPAN_KIND, spec.spanKind);
      }
      if (spec.serviceName != null) {
        agentSpan.setServiceName(spec.serviceName);
      }
      if (spec.samplingPriority != 0) {
        agentSpan.setSamplingPriority(spec.samplingPriority, SamplingMechanism.DEFAULT);
      }
      if (spec.error) {
        agentSpan.setError(true);
        if (spec.errorMessage != null) {
          agentSpan.setErrorMessage(spec.errorMessage);
        }
      }
      if (spec.measured) {
        agentSpan.setMeasured(true);
      }
      if (spec.httpStatusCode != 0) {
        agentSpan.setHttpStatusCode(spec.httpStatusCode);
      }

      spec.extraTags.forEach((key, value) -> {
        if (value instanceof String) agentSpan.setTag(key, (String) value);
        else if (value instanceof Long) agentSpan.setTag(key, (long) (Long) value);
        else if (value instanceof Boolean) agentSpan.setTag(key, (boolean) (Boolean) value);
        else if (value instanceof Double) agentSpan.setTag(key, (double) (Double) value);
      });

      for (LinkSpec link : spec.links) {
        agentSpan.addLink(
            SpanLink.from(
                spans.get(link.targetIndex).spanContext(),
                link.traceFlags,
                link.traceState,
                link.attributes));
      }

      agentSpan.finish(spec.finishMicros);
      spans.add((DDSpan) agentSpan);
    }
    return spans;
  }

  // ── verification helpers ──────────────────────────────────────────────────

  /**
   * Parses a {@code Resource} message body and asserts it contains a {@code service.name}
   * attribute.
   *
   * <pre>
   *   Resource { repeated KeyValue attributes = 1; }
   * </pre>
   */
  private static void verifyResource(CodedInputStream resource) throws IOException {
    boolean foundServiceName = false;
    while (!resource.isAtEnd()) {
      int tag = resource.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 1) {
        String key = readKeyValueKey(resource.readBytes().newCodedInput());
        if ("service.name".equals(key)) {
          foundServiceName = true;
        }
      } else {
        resource.skipField(tag);
      }
    }
    assertTrue(foundServiceName, "Resource must contain a 'service.name' attribute");
  }

  /**
   * Parses an {@code InstrumentationScope} message body and asserts the scope name is the empty
   * string used by the default trace scope.
   *
   * <pre>
   *   InstrumentationScope { string name = 1; string version = 2; }
   * </pre>
   */
  private static void verifyDefaultScope(CodedInputStream scope) throws IOException {
    String parsedName = null;
    while (!scope.isAtEnd()) {
      int tag = scope.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 1) {
        parsedName = scope.readString();
      } else {
        scope.skipField(tag);
      }
    }
    assertEquals("", parsedName, "default trace scope must have an empty name");
  }

  /**
   * Parses a {@code Span} message body and asserts all fields match the given DDSpan and SpanSpec.
   *
   * <pre>
   *   Span { trace_id=1, span_id=2, trace_state=3, parent_span_id=4, name=5, kind=6,
   *          start_time_unix_nano=7, end_time_unix_nano=8, attributes=9 (repeated),
   *          links=13 (repeated), status=15, flags=16 }
   * </pre>
   */
  private static void verifySpan(
      CodedInputStream spanData,
      DDSpan originalSpan,
      SpanSpec spec,
      String caseName,
      boolean otelSemanticsEnabled)
      throws IOException {
    byte[] parsedTraceId = null;
    byte[] parsedSpanId = null;
    byte[] parsedParentSpanId = null;
    String parsedName = null;
    int parsedKind = -1;
    long parsedStartNano = -1;
    long parsedEndNano = -1;
    int parsedFlags = 0;
    boolean statusFound = false;
    boolean statusIsError = false;
    String parsedStatusMessage = null;
    Set<String> attrKeys = new HashSet<>();
    int linkCount = 0;

    while (!spanData.isAtEnd()) {
      int tag = spanData.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 1:
          parsedTraceId = spanData.readBytes().toByteArray();
          break;
        case 2:
          parsedSpanId = spanData.readBytes().toByteArray();
          break;
        case 3:
          spanData.skipField(
              tag); // trace_state: absent for locally-started spans, present when propagated
          break;
        case 4:
          parsedParentSpanId = spanData.readBytes().toByteArray();
          break;
        case 5:
          parsedName = spanData.readString();
          break;
        case 6:
          parsedKind = spanData.readEnum();
          break;
        case 7:
          parsedStartNano = spanData.readFixed64();
          break;
        case 8:
          parsedEndNano = spanData.readFixed64();
          break;
        case 9:
          attrKeys.add(readKeyValueKey(spanData.readBytes().newCodedInput()));
          break;
        case 13:
          verifyLink(spanData.readBytes().newCodedInput(), spec.links[linkCount], caseName);
          linkCount++;
          break;
        case 15:
          {
            CodedInputStream status = spanData.readBytes().newCodedInput();
            statusFound = true;
            while (!status.isAtEnd()) {
              int st = status.readTag();
              switch (WireFormat.getTagFieldNumber(st)) {
                case 2:
                  parsedStatusMessage = status.readString();
                  break;
                case 3:
                  statusIsError = status.readEnum() == 2; // STATUS_CODE_ERROR = 2
                  break;
                default:
                  status.skipField(st);
              }
            }
            break;
          }
        case 16:
          parsedFlags = spanData.readFixed32();
          break;
        default:
          spanData.skipField(tag);
      }
    }

    // ── trace_id (field 1): 16 bytes ─────────────────────────────────────────
    assertNotNull(parsedTraceId, "trace_id must be present [" + caseName + "]");
    assertEquals(16, parsedTraceId.length, "trace_id must be 16 bytes [" + caseName + "]");
    if (spec.use128BitTraceId) {
      // high-order part of traceId occupies parsedTraceId[0..7] (big-endian)
      long highOrderBytes = readBigEndianLong(parsedTraceId);
      assertNotEquals(
          0L,
          highOrderBytes,
          "128-bit trace_id high-order bytes must be non-zero [" + caseName + "]");
    }

    // ── span_id (field 2): 8 bytes, encodes span.getSpanId() ─────────────────
    assertNotNull(parsedSpanId, "span_id must be present [" + caseName + "]");
    assertEquals(8, parsedSpanId.length, "span_id must be 8 bytes [" + caseName + "]");
    assertEquals(
        originalSpan.getSpanId(),
        readBigEndianLong(parsedSpanId),
        "span_id mismatch [" + caseName + "]");

    // ── parent_span_id (field 4) ──────────────────────────────────────────────
    if (spec.parentIndex >= 0) {
      assertNotNull(
          parsedParentSpanId, "parent_span_id must be present for child span [" + caseName + "]");
      assertEquals(
          8, parsedParentSpanId.length, "parent_span_id must be 8 bytes [" + caseName + "]");
      assertEquals(
          originalSpan.getParentId(),
          readBigEndianLong(parsedParentSpanId),
          "parent_span_id mismatch [" + caseName + "]");
    } else {
      // root spans either omit the field or write zero bytes
      if (parsedParentSpanId != null) {
        assertEquals(
            0L,
            readBigEndianLong(parsedParentSpanId),
            "root span parent_span_id must be zero [" + caseName + "]");
      }
    }

    // ── name (field 5): resource name ─────────────────────────────────────────
    assertEquals(
        spec.resourceName, parsedName, "Span.name (resource name) mismatch [" + caseName + "]");

    // ── kind (field 6): SpanKind enum ─────────────────────────────────────────
    assertEquals(expectedKind(spec.spanKind), parsedKind, "kind mismatch [" + caseName + "]");
    // under OTel semantics the kind field alone carries span.kind; otherwise it's also a tag
    assertEquals(
        !otelSemanticsEnabled && spec.spanKind != null,
        attrKeys.contains("span.kind"),
        "span.kind attribute mismatch [" + caseName + "]; got " + attrKeys);

    // ── start_time_unix_nano (field 7) ────────────────────────────────────────
    assertEquals(
        spec.startMicros * 1000L,
        parsedStartNano,
        "start_time_unix_nano mismatch [" + caseName + "]");

    // ── end_time_unix_nano (field 8) ──────────────────────────────────────────
    assertEquals(
        spec.finishMicros * 1000L, parsedEndNano, "end_time_unix_nano mismatch [" + caseName + "]");

    // ── flags (field 16): SAMPLED flag reflects span.samplingPriority() > 0 ──
    // The default tracer sampler keeps all spans (priority > 0), so the SAMPLED flag is set for
    // every span. We verify it is set when we've explicitly requested it; we don't assert it is
    // absent otherwise because the default sampler may still set a positive priority.
    if (spec.samplingPriority > 0) {
      assertTrue(
          (parsedFlags & SAMPLED_TRACE_FLAG) != 0,
          "SAMPLED flag must be set in flags [" + caseName + "]");
    }

    // ── attributes (field 9): mandatory Datadog attributes ───────────────────
    assertTrue(
        attrKeys.contains("resource.name"),
        "attributes must include 'resource.name' [" + caseName + "]");
    assertTrue(
        attrKeys.contains("operation.name"),
        "attributes must include 'operation.name' [" + caseName + "]");
    if (spec.spanType != null) {
      assertTrue(
          attrKeys.contains("span.type"), "attributes must include 'span.type' [" + caseName + "]");
    } else {
      assertFalse(
          attrKeys.contains("span.type"),
          "attributes must omit 'span.type' when null [" + caseName + "]");
    }

    // service.name attribute is written only when the span's service differs from the default
    if (spec.serviceName != null) {
      assertTrue(
          attrKeys.contains("service.name"),
          "attributes must include 'service.name' when service is overridden [" + caseName + "]");
    }

    // Assert the selected namespace spelling and reject the other. HTTP status is checked
    // separately because interception moves it out of the TagMap before serialization.
    for (String key : spec.extraTags.keySet()) {
      if ("http.status_code".equals(key)) {
        // Not a tag-map entry by the time it is serialized: the set path intercepts it into
        // Metadata.httpStatusCode, so it never reaches the per-entry projection and instead is
        // resolved through the fixed HTTP_STATUS_CODE_KEY constant (see the intercepted-status
        // assertion below).
        String expectedStatusKey =
            otelSemanticsEnabled ? "http.response.status_code" : "http.status_code";
        String otherStatusKey =
            otelSemanticsEnabled ? "http.status_code" : "http.response.status_code";
        assertTrue(
            attrKeys.contains(expectedStatusKey),
            "intercepted status must be emitted as '"
                + expectedStatusKey
                + "' ["
                + caseName
                + "]; got "
                + attrKeys);
        assertFalse(
            attrKeys.contains(otherStatusKey),
            "intercepted status must not also appear as '"
                + otherStatusKey
                + "' ["
                + caseName
                + "]");
        continue;
      }
      long id = KnownTagCodec.keyOf(key);
      String otelName = id != 0L ? KnownTagCodec.openTelemetryNameOf(id) : null;
      String expected = otelSemanticsEnabled && otelName != null ? otelName : key;
      assertTrue(
          attrKeys.contains(expected),
          "attributes must include extra tag '"
              + key
              + "' as '"
              + expected
              + "' ["
              + caseName
              + "]; got "
              + attrKeys);
      if (otelSemanticsEnabled && otelName != null) {
        assertFalse(
            attrKeys.contains(key),
            "renamed tag '"
                + key
                + "' must not also appear under its Datadog name ["
                + caseName
                + "]");
      } else if (otelName != null) {
        assertFalse(
            attrKeys.contains(otelName),
            "tag '"
                + key
                + "' must not appear under its OpenTelemetry name '"
                + otelName
                + "' when OTel semantics are disabled ["
                + caseName
                + "]");
      }
    }

    if (spec.measured) {
      assertTrue(
          attrKeys.contains("_dd.measured"),
          "attributes must include '_dd.measured' for measured spans [" + caseName + "]");
    }
    if (spec.httpStatusCode != 0) {
      // Intercepted into Metadata.httpStatusCode rather than left in the tag map, so its name comes
      // from a key constant in OtlpTraceProto (HTTP_STATUS_CODE_KEY / HTTP_STATUS_CODE_KEY_DD) and
      // not from the per-entry projection. Emitted as an int attribute, matching the
      // semantic-conventions type, since Metadata now carries the status as an int; under its
      // OpenTelemetry name only when OTel semantics are enabled, else its Datadog name.
      String expectedStatusKey =
          otelSemanticsEnabled ? "http.response.status_code" : "http.status_code";
      String otherStatusKey =
          otelSemanticsEnabled ? "http.status_code" : "http.response.status_code";
      assertTrue(
          attrKeys.contains(expectedStatusKey),
          "attributes must include '"
              + expectedStatusKey
              + "' when set via setHttpStatusCode ["
              + caseName
              + "]; got "
              + attrKeys);
      assertFalse(
          attrKeys.contains(otherStatusKey),
          "status code must not also be emitted as '" + otherStatusKey + "' [" + caseName + "]");
    }
    if (spec.origin != null) {
      assertTrue(
          attrKeys.contains("_dd.origin"),
          "attributes must include '_dd.origin' when origin is set [" + caseName + "]");
    }

    // ── status (field 15) ─────────────────────────────────────────────────────
    if (spec.error) {
      assertTrue(statusFound, "status must be present for error span [" + caseName + "]");
      assertTrue(statusIsError, "status.code must be ERROR(2) [" + caseName + "]");
      if (spec.errorMessage != null) {
        assertEquals(
            spec.errorMessage, parsedStatusMessage, "status.message mismatch [" + caseName + "]");
      } else {
        assertNull(
            parsedStatusMessage, "status.message must be absent when not set [" + caseName + "]");
      }
    } else {
      assertFalse(statusFound, "status must be absent for non-error span [" + caseName + "]");
    }

    // ── links (field 13) ──────────────────────────────────────────────────────
    assertEquals(spec.links.length, linkCount, "link count mismatch [" + caseName + "]");
  }

  /**
   * Parses a {@code Span.Link} message body and verifies trace_id, span_id, and (if expected) link
   * attributes are present.
   *
   * <pre>
   *   Link { bytes trace_id = 1; bytes span_id = 2; string trace_state = 3;
   *          KeyValue attributes = 4; fixed32 flags = 6; }
   * </pre>
   */
  private static void verifyLink(CodedInputStream link, LinkSpec linkSpec, String caseName)
      throws IOException {
    byte[] traceId = null;
    byte[] spanId = null;
    String parsedTraceState = null;
    Set<String> linkAttrKeys = new HashSet<>();
    int parsedFlags = 0;
    while (!link.isAtEnd()) {
      int tag = link.readTag();
      switch (WireFormat.getTagFieldNumber(tag)) {
        case 1:
          traceId = link.readBytes().toByteArray();
          break;
        case 2:
          spanId = link.readBytes().toByteArray();
          break;
        case 3:
          parsedTraceState = link.readString();
          break;
        case 4:
          linkAttrKeys.add(readKeyValueKey(link.readBytes().newCodedInput()));
          break;
        case 6:
          parsedFlags = link.readFixed32();
          break;
        default:
          link.skipField(tag);
      }
    }
    assertNotNull(traceId, "Link.trace_id must be present [" + caseName + "]");
    assertEquals(16, traceId.length, "Link.trace_id must be 16 bytes [" + caseName + "]");
    assertNotNull(spanId, "Link.span_id must be present [" + caseName + "]");
    assertEquals(8, spanId.length, "Link.span_id must be 8 bytes [" + caseName + "]");
    if (!linkSpec.traceState.isEmpty()) {
      assertEquals(
          linkSpec.traceState, parsedTraceState, "Link.trace_state mismatch [" + caseName + "]");
    } else {
      assertNull(parsedTraceState, "empty Link.trace_state should be omitted [" + caseName + "]");
    }
    // SpanLink.from() ORs in the SAMPLED_FLAG (0x01) when the target context has positive
    // sampling priority, which all test anchor spans have via the default tracer sampler.
    int expectedFlags = Byte.toUnsignedInt((byte) (linkSpec.traceFlags | 0x01));
    assertEquals(expectedFlags, parsedFlags, "Link.flags mismatch [" + caseName + "]");
    for (String expectedKey : linkSpec.attributes.asMap().keySet()) {
      assertTrue(
          linkAttrKeys.contains(expectedKey),
          "Link attributes must include '" + expectedKey + "' [" + caseName + "]");
    }
  }

  // ── proto parsing helpers ─────────────────────────────────────────────────

  /**
   * Returns the expected SpanKind enum value for the given Datadog span kind tag value.
   *
   * <pre>
   *   SPAN_KIND_UNSPECIFIED = 0  (default)
   *   SPAN_KIND_INTERNAL    = 1
   *   SPAN_KIND_SERVER      = 2
   *   SPAN_KIND_CLIENT      = 3
   *   SPAN_KIND_PRODUCER    = 4
   *   SPAN_KIND_CONSUMER    = 5
   * </pre>
   */
  private static int expectedKind(String spanKind) {
    if (SPAN_KIND_INTERNAL.equals(spanKind)) return 1;
    if (SPAN_KIND_SERVER.equals(spanKind)) return 2;
    if (SPAN_KIND_CLIENT.equals(spanKind)) return 3;
    if (SPAN_KIND_PRODUCER.equals(spanKind)) return 4;
    if (SPAN_KIND_CONSUMER.equals(spanKind)) return 5;
    return 0; // UNSPECIFIED
  }

  /**
   * Reads a {@code KeyValue} body and returns the key (field 1). The value is skipped; its encoding
   * is covered by {@code OtlpCommonProtoTest}.
   */
  private static String readKeyValueKey(CodedInputStream keyValue) throws IOException {
    while (!keyValue.isAtEnd()) {
      int tag = keyValue.readTag();
      if (WireFormat.getTagFieldNumber(tag) == 1) {
        return keyValue.readString();
      }
      keyValue.skipField(tag);
    }
    return null;
  }

  /** Reads a big-endian 64-bit value from the first 8 bytes of the given array. */
  private static long readBigEndianLong(byte[] bytes) {
    long value = 0;
    for (int i = 0; i < 8; i++) {
      value = (value << 8) | (bytes[i] & 0xFF);
    }
    return value;
  }
}
