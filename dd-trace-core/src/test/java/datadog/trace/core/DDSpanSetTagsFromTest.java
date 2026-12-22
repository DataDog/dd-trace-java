package datadog.trace.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.trace.api.DDTags;
import datadog.trace.api.KnownTags;
import datadog.trace.bootstrap.instrumentation.api.SpanData;
import datadog.trace.bootstrap.instrumentation.api.TagContributor;
import datadog.trace.bootstrap.instrumentation.api.TagExtractor;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.taginterceptor.TagInterceptor;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code DDSpan.setTagsFrom}: the contributor or extractor runs holding the span's tag lock once,
 * through a short-lived {@link SpanData} that keeps the span's tag semantics.
 */
class DDSpanSetTagsFromTest extends DDCoreJavaSpecification {
  private CoreTracer tracer;

  @BeforeEach
  void setup() {
    tracer = tracerBuilder().writer(new ListWriter()).build();
  }

  @AfterEach
  void tearDown() {
    tracer.close();
  }

  private DDSpan start() {
    return (DDSpan) tracer.startSpan("test-instr", "tags-from.op");
  }

  /**
   * A non-String value, shared so both spans hold the same object (StringBuilder has no equals).
   */
  private static final Object OBJECT_VALUE = new StringBuilder("built");

  /** The same writes either way: known tags by id and by name, custom tags, every value type. */
  private static void writeTags(SpanData span) {
    span.setTag(KnownTags.HTTP_ROUTE, "/users/{id}");
    span.setTag(KnownTags.HTTP_STATUS_CODE, 503);
    span.setTag(Tags.COMPONENT, "jdbc");
    span.setTag("custom.string", "value");
    span.setTag("custom.object", OBJECT_VALUE);
    span.setTag("custom.bool", true);
    span.setTag("custom.int", 7);
    span.setTag("custom.long", 8L);
    span.setTag("custom.float", 1.5f);
    span.setTag("custom.double", 2.5d);
    span.setTag("custom.removed", "gone");
    span.setTag("custom.removed", (Object) null);
    // An empty String removes the tag, by id and by name, as DDSpan.setTag does.
    span.setTag(KnownTags.HTTP_QUERY_STRING, "a=1");
    span.setTag(KnownTags.HTTP_QUERY_STRING, "");
    span.setTag("custom.emptied", "value");
    span.setTag("custom.emptied", "");
    // So does an empty CharSequence, by id and by name.
    span.setTag(KnownTags.HTTP_URL, (CharSequence) new StringBuilder("http://host/a"));
    span.setTag(KnownTags.HTTP_URL, (CharSequence) new StringBuilder());
    span.setTag("custom.chars", (CharSequence) new StringBuilder("chars"));
    span.setTag("custom.chars", (CharSequence) new StringBuilder());
  }

  @Test
  void aContributorSetsWhatTheSameSetTagCallsWouldSet() {
    DDSpan oneByOne = start();
    DDSpan batched = start();
    try {
      writeTags(oneByOne);
      TagContributor contributor = DDSpanSetTagsFromTest::writeTags;
      assertSame(batched, batched.setTagsFrom(contributor));

      // compared as plain maps: TagMap.equals isn't Map content equality
      assertEquals(new TreeMap<>(oneByOne.getTags()), new TreeMap<>(batched.getTags()));
      assertNull(batched.getTag("custom.removed"));
      assertNull(batched.getTag(KnownTags.HTTP_QUERY_STRING_NAME));
      assertNull(batched.getTag("custom.emptied"));
      assertNull(batched.getTag(KnownTags.HTTP_URL_NAME));
      assertNull(batched.getTag("custom.chars"));
    } finally {
      oneByOne.finish();
      batched.finish();
    }
  }

  @Test
  void anExtractorSeesTheSpanTagSemanticsIncludingInterception() {
    DDSpan span = start();
    try {
      TagExtractor<String> extractor =
          (resource, target) -> {
            target.setTag(DDTags.RESOURCE_NAME, resource); // intercepted: becomes the resource
            target.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_CLIENT); // intercepted: the cached kind
            target.setTag(KnownTags.HTTP_ROUTE, "/orders");
            // reads inside the batch see the batch's own writes
            target.setTag("custom.route.seen", String.valueOf(target.getTag(Tags.HTTP_ROUTE)));
          };
      span.setTagsFrom("GET /orders", extractor);

      assertEquals("GET /orders", span.getResourceName().toString());
      assertEquals(Tags.SPAN_KIND_CLIENT, span.getSpanKindString());
      assertEquals("/orders", span.getTag("custom.route.seen"));
    } finally {
      span.finish();
    }
  }

  @Test
  void theSpanLevelSettersWorkInsideTheBatch() {
    DDSpan span = start();
    try {
      span.setTagsFrom(
          (TagContributor)
              target -> target.setResourceName("batched").setError(true).setMeasured(true));

      assertEquals("batched", span.getResourceName().toString());
      assertTrue(span.isError());
      assertTrue(span.isMeasured());
    } finally {
      span.finish();
    }
  }

  /** As DDSpan.setTag does, an int status sets the status field before any interceptor runs. */
  @Test
  void anIntStatusSetsTheStatusFieldEvenIfTheInterceptorLeavesIt() {
    CoreTracer plain =
        tracerBuilder()
            .writer(new ListWriter())
            .tagInterceptor(mock(TagInterceptor.class)) // intercepts nothing
            .build();
    try {
      DDSpan byId = (DDSpan) plain.startSpan("test-instr", "status.by-id");
      DDSpan byName = (DDSpan) plain.startSpan("test-instr", "status.by-name");
      byId.setTagsFrom((TagContributor) target -> target.setTag(KnownTags.HTTP_STATUS_CODE, 503));
      byName.setTagsFrom((TagContributor) target -> target.setTag(Tags.HTTP_STATUS, 404));

      assertEquals(503, byId.getHttpStatusCode());
      assertEquals(404, byName.getHttpStatusCode());
      byId.finish();
      byName.finish();
    } finally {
      plain.close();
    }
  }

  /** As the unlocked setters do, a null key is ignored, and the rest of the batch still applies. */
  @Test
  void aNullKeyIsIgnoredWithoutAbortingTheBatch() {
    DDSpan span = start();
    try {
      span.setTagsFrom(
          (TagContributor)
              target ->
                  target
                      .setTag((String) null, (CharSequence) "")
                      .setTag((String) null, "value")
                      .setTag((String) null, (Object) OBJECT_VALUE)
                      .setTag((String) null, true)
                      .setTag((String) null, 1)
                      .setTag((String) null, 1L)
                      .setTag((String) null, 1f)
                      .setTag((String) null, 1d)
                      .setTag("custom.after", "applied"));

      assertEquals("applied", span.getTag("custom.after"));
    } finally {
      span.finish();
    }
  }

  @Test
  void aNullSourceOrContributorIsSkipped() {
    DDSpan span = start();
    try {
      TagExtractor<String> extractor = (source, target) -> target.setTag("custom.ran", true);
      assertSame(span, span.setTagsFrom(null, extractor));
      assertSame(span, span.setTagsFrom((TagContributor) null));
      assertFalse(span.getTags().containsKey("custom.ran"));
    } finally {
      span.finish();
    }
  }

  @Test
  void theBatchsSpanDataMustNotOutliveTheCall() {
    DDSpan span = start();
    try {
      AtomicReference<SpanData> kept = new AtomicReference<>();
      span.setTagsFrom((TagContributor) kept::set);

      // assertions are on in tests, so a write outside the lock is caught
      assertThrows(AssertionError.class, () -> kept.get().setTag("custom.late", "late"));
    } finally {
      span.finish();
    }
  }
}
