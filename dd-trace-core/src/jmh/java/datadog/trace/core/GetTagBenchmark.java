package datadog.trace.core;

import static datadog.trace.api.KnownTags.HTTP_METHOD;
import static datadog.trace.api.KnownTags.HTTP_METHOD_NAME;
import static datadog.trace.api.KnownTags.HTTP_ROUTE;
import static datadog.trace.api.KnownTags.HTTP_ROUTE_NAME;
import static datadog.trace.api.KnownTags.HTTP_STATUS_CODE;
import static datadog.trace.api.KnownTags.HTTP_STATUS_CODE_NAME;
import static datadog.trace.api.KnownTags.PEER_HOSTNAME;
import static datadog.trace.api.KnownTags.PEER_HOSTNAME_NAME;
import static datadog.trace.api.KnownTags.SPAN_KIND;
import static datadog.trace.api.KnownTags.SPAN_KIND_NAME;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import datadog.trace.api.KnownTags;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures reading tags back from a live span, by how the tag is named: a known tag's name, a
 * custom name, an OpenTelemetry name ({@code server.address}, which the core treats as a custom
 * name), and misses. {@code getTag} takes the span's tag lock; {@code unsafeGetTag} reads without
 * it, as the tracer's internal readers do.
 *
 * <p>The {@code *_getTagById} arms read the same tags with {@code getTag(long)}, by {@code
 * KnownTags} id, and pair with the name arm of the same prefix. {@code span.kind} and {@code
 * http.status_code} are served from fields rather than the store, by either path; their id arms
 * show the intercepted-bit checks, which fold away for a constant id. {@code
 * knownTag_getTagByNonConstantId} keeps the id opaque to the JIT, so those checks stay.
 */
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(value = 3)
public class GetTagBenchmark {
  static final CoreTracer TRACER = CoreTracer.builder().build();
  private DDSpan span;
  /**
   * The known tags the span holds, read in turn by the {@code *_cycle} arms so a read's cost is
   * averaged over the span's tags rather than decided by whether one particular tag collides in its
   * bucket. A power-of-two length lets the index wrap with a mask.
   */
  private static final String[] KNOWN_HELD =
      {SPAN_KIND_NAME, HTTP_ROUTE_NAME, PEER_HOSTNAME_NAME, HTTP_STATUS_CODE_NAME};
  /**
   * {@link #KNOWN_HELD} by id, in the same order.
   */
  private static final long[] KNOWN_HELD_IDS =
      {SPAN_KIND, HTTP_ROUTE, PEER_HOSTNAME, HTTP_STATUS_CODE};
  private int next;
  private long nonConstantTagId;

  @Setup
  public void setup() {
    nonConstantTagId = HTTP_ROUTE;
    span = (DDSpan) TRACER.startSpan("benchmark", "get.tag");
    span.setTag(SPAN_KIND_NAME, "client");
    span.setTag(HTTP_ROUTE_NAME, "/users/{id}");
    span.setTag(PEER_HOSTNAME_NAME, "db.example");
    span.setTag(HTTP_STATUS_CODE_NAME, 200);
    span.setTag("my.custom.tag", "custom");
    span.setTag("my.other.tag", 42);
  }

  @TearDown
  public void tearDown() {
    span.finish();
  }

  @Benchmark
  public Object knownTag_getTag() {
    return span.getTag(HTTP_ROUTE_NAME);
  }

  @Benchmark
  public Object customTag_getTag() {
    return span.getTag("my.custom.tag");
  }

  @Benchmark
  public Object aliasName_getTag() {
    return span.getTag("server.address");
  }

  @Benchmark
  public Object missingTag_getTag() {
    return span.getTag("not.there");
  }

  /**
   * A known tag the span doesn't hold: a clear slot bit can answer without a probe.
   */
  @Benchmark
  public Object missingKnownTag_getTag() {
    return span.getTag(HTTP_METHOD_NAME);
  }

  @Benchmark
  public Object missingKnownTag_unsafeGetTag() {
    return span.unsafeGetTag(HTTP_METHOD_NAME);
  }

  @Benchmark
  public Object knownTag_unsafeGetTag() {
    return span.unsafeGetTag(HTTP_ROUTE_NAME);
  }

  /**
   * Every known tag the span holds, in turn; see {@link #KNOWN_HELD}.
   */
  @Benchmark
  public Object knownTags_cycle_unsafeGetTag() {
    return span.unsafeGetTag(KNOWN_HELD[next++ & (KNOWN_HELD.length - 1)]);
  }

  @Benchmark
  public Object knownTags_cycle_getTag() {
    return span.getTag(KNOWN_HELD[next++ & (KNOWN_HELD.length - 1)]);
  }

  @Benchmark
  public Object customTag_unsafeGetTag() {
    return span.unsafeGetTag("my.custom.tag");
  }

  @Benchmark
  public Object knownTag_getTagById() {
    return span.getTag(HTTP_ROUTE);
  }

  @Benchmark
  public Object knownTag_getTagByNonConstantId() {
    return span.getTag(nonConstantTagId);
  }

  /**
   * The id for {@code server.address} on this client span: {@code peer.hostname}. The name path
   * resolves it by span kind after a miss; the id names the tag directly.
   */
  @Benchmark
  public Object aliasName_getTagById() {
    return span.getTag(KnownTags.Outbound.SERVER_ADDRESS);
  }

  @Benchmark
  public Object missingKnownTag_getTagById() {
    return span.getTag(HTTP_METHOD);
  }

  @Benchmark
  public Object spanKind_getTag() {
    return span.getTag(SPAN_KIND_NAME);
  }

  @Benchmark
  public Object spanKind_getTagById() {
    return span.getTag(SPAN_KIND);
  }

  @Benchmark
  public Object httpStatusCode_getTag() {
    return span.getTag(HTTP_STATUS_CODE_NAME);
  }

  @Benchmark
  public Object httpStatusCode_getTagById() {
    return span.getTag(HTTP_STATUS_CODE);
  }

  /**
   * {@link #knownTags_cycle_getTag} by id; the ids come from an array, so none is constant.
   */
  @Benchmark
  public Object knownTags_cycle_getTagById() {
    return span.getTag(KNOWN_HELD_IDS[next++ & (KNOWN_HELD_IDS.length - 1)]);
  }
}
