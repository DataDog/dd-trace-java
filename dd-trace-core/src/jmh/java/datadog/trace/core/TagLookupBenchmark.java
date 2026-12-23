package datadog.trace.core;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import datadog.trace.api.KnownTags;
import datadog.trace.api.TagLookup;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Reading a fixed set of tags from a span: one {@code getTag} per name, each taking the span's tag
 * lock, against one bulk {@code getTagsAsStrings} / {@code getTags} over a prebuilt {@link
 * TagLookup}, which takes the lock once. The {@code unsafe*} arms read without the lock, so the gap
 * between {@code getTagsAsStrings} and {@code unsafeGetTagsAsStrings} is the cost of the one lock
 * acquisition.
 *
 * <p>{@code held*} arms read four tags the span holds; {@code missing*} arms read four known tags
 * it doesn't (the common case for a reader looking for optional tags), where the bulk read also
 * skips the per-name lookups with a slot-mask test. The {@code *_shared} arms have four threads
 * read the same span, so the tag lock is contended.
 */
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(value = 3, jvmArgsAppend = "-DTEST_LOG_LEVEL=warn")
public class TagLookupBenchmark {
  static final CoreTracer TRACER = CoreTracer.builder().build();

  static final String[] HELD = {
    KnownTags.HTTP_ROUTE_NAME,
    KnownTags.PEER_HOSTNAME_NAME,
    KnownTags.DB_INSTANCE_NAME,
    KnownTags.COMPONENT_NAME
  };

  static final String[] MISSING = {
    KnownTags.DB_USER_NAME,
    KnownTags.HTTP_METHOD_NAME,
    KnownTags.MESSAGING_DESTINATION_NAME_NAME,
    KnownTags.RPC_SERVICE_NAME
  };

  static final TagLookup HELD_LOOKUP = TagLookup.of(HELD);
  static final TagLookup MISSING_LOOKUP = TagLookup.of(MISSING);

  /**
   * A client span holding the {@link #HELD} tags and a custom one, and none of {@link #MISSING}.
   */
  static DDSpan newSpan() {
    DDSpan span = (DDSpan) TRACER.startSpan("benchmark", "tag.lookup");
    span.setTag(KnownTags.SPAN_KIND_NAME, "client");
    span.setTag(KnownTags.HTTP_ROUTE_NAME, "/users/{id}");
    span.setTag(KnownTags.PEER_HOSTNAME_NAME, "db.example");
    span.setTag(KnownTags.DB_INSTANCE_NAME, "orders");
    span.setTag(KnownTags.COMPONENT_NAME, "jdbc");
    span.setTag("my.custom.tag", "custom");
    return span;
  }

  /** One {@code getTag} per name, collected as {@code AgentSpan}'s default bulk read does. */
  static String[] eachGetTag(DDSpan span, String[] names) {
    String[] out = null;
    for (int i = 0; i < names.length; i++) {
      Object value = span.getTag(names[i]);
      if (value != null) {
        if (out == null) {
          out = new String[names.length];
        }
        out[i] = value.toString();
      }
    }
    return out;
  }

  /** One {@code unsafeGetTag} per name. */
  static String[] eachUnsafeGetTag(DDSpan span, String[] names) {
    String[] out = null;
    for (int i = 0; i < names.length; i++) {
      Object value = span.unsafeGetTag(names[i]);
      if (value != null) {
        if (out == null) {
          out = new String[names.length];
        }
        out[i] = value.toString();
      }
    }
    return out;
  }

  private DDSpan span;

  @Setup
  public void setup() {
    span = newSpan();
  }

  @TearDown
  public void tearDown() {
    span.finish();
  }

  @Benchmark
  public String[] held_eachGetTag() {
    return eachGetTag(span, HELD);
  }

  @Benchmark
  public String[] held_getTagsAsStrings() {
    return span.getTagsAsStrings(HELD_LOOKUP);
  }

  @Benchmark
  public Object[] held_getTags() {
    return span.getTags(HELD_LOOKUP);
  }

  @Benchmark
  public String[] held_eachUnsafeGetTag() {
    return eachUnsafeGetTag(span, HELD);
  }

  @Benchmark
  public String[] held_unsafeGetTagsAsStrings() {
    return span.unsafeGetTagsAsStrings(HELD_LOOKUP);
  }

  @Benchmark
  public String[] missing_eachGetTag() {
    return eachGetTag(span, MISSING);
  }

  @Benchmark
  public String[] missing_getTagsAsStrings() {
    return span.getTagsAsStrings(MISSING_LOOKUP);
  }

  /** One span read by every benchmark thread, so the span's tag lock is contended. */
  @State(Scope.Benchmark)
  public static class SharedSpan {
    DDSpan span;

    @Setup
    public void setup() {
      span = newSpan();
    }

    @TearDown
    public void tearDown() {
      span.finish();
    }
  }

  @Benchmark
  @Threads(4)
  public String[] held_eachGetTag_shared(SharedSpan shared) {
    return eachGetTag(shared.span, HELD);
  }

  @Benchmark
  @Threads(4)
  public String[] held_getTagsAsStrings_shared(SharedSpan shared) {
    return shared.span.getTagsAsStrings(HELD_LOOKUP);
  }
}
