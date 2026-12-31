package com.datadog.iast;

import static com.datadog.iast.model.json.JsonAssertions.assertJsonResource;
import static com.datadog.iast.test.TaintedObjectsUtils.noOpTaintedObjects;
import static datadog.trace.api.config.IastConfig.IAST_DEDUPLICATION_ENABLED;
import static datadog.trace.api.config.IastConfig.IAST_STACKTRACE_ENABLED_DEPRECATED;
import static datadog.trace.api.gateway.RequestContextSlot.IAST;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Location;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityBatch;
import com.datadog.iast.model.VulnerabilityType;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.ProductTraceSource;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.TracerAPI;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.AgentTaskScheduler;
import datadog.trace.util.stacktrace.StackTraceEvent;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ReporterTest extends DDJavaSpecification {
  private static final TracerAPI ORIGINAL_TRACER = AgentTracer.get();
  private static final String IAST_TAG = "iast";
  private static final String STACK_META_STRUCT_KEY = "_dd.stack";
  private static final String ASM_KEEP_TAG = "asm.keep";
  private static final String TRACE_SOURCE_TAG = "_dd.p.ts";
  private static final String IAST_ENABLED_TAG = "_dd.iast.enabled";

  /**
   * Vulnerabilities reported without an active span.
   */
  enum SpanlessVulnerability {
    WEAK_HASH {
      @Override
      Vulnerability build() {
        return new Vulnerability(
            VulnerabilityType.WEAK_HASH,
            stackLocation(null, 1),
            new Evidence("MD5")
        );
      }
    },
    INSECURE_COOKIE {
      @Override
      Vulnerability build() {
        return new Vulnerability(
            VulnerabilityType.INSECURE_COOKIE,
            stackLocation(null, 1),
            new Evidence("cookie-name")
        );
      }
    },
    XCONTENTTYPE_HEADER_MISSING {
      @Override
      Vulnerability build() {
        return new Vulnerability(
            VulnerabilityType.XCONTENTTYPE_HEADER_MISSING,
            Location.forSpan(null),
            null
        );
      }
    };
    abstract Vulnerability build();
  }

  @AfterEach
  void cleanup() {
    AgentTracer.forceRegister(ORIGINAL_TRACER);
  }

  @Test
  void basicVulnerabilityReporting() throws IOException, JSONException {
    // given
    Reporter reporter = new Reporter();
    TraceSegment traceSegment = mock(TraceSegment.class);
    IastRequestContext ctx = new IastRequestContext(noOpTaintedObjects());
    RequestContext reqCtx = mock(RequestContext.class);
    long spanId = 123456;
    AtomicReference<Object> batch = recordIastData(traceSegment);
    Map<String, List<StackTraceEvent>> stackTraceBatch = new ConcurrentHashMap<>();

    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.getSpanId()).thenReturn(spanId);

    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 1), new Evidence("MD5"));
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    when(reqCtx.getData(IAST)).thenReturn(ctx);
    doReturn(stackTraceBatch).when(reqCtx).getOrCreateMetaStructTop(
        eq(STACK_META_STRUCT_KEY),
        any()
    );
    // when
    reporter.report(span, vulnerability);
    // then
    verify(reqCtx).getTraceSegment();
    verify(reqCtx).getData(IAST);
    verify(traceSegment).getDataTop(IAST_TAG);
    verify(traceSegment).setDataTop(eq(IAST_TAG), any());
    assertJsonResource(getClass(), "reporter-one-vulnerability.json", batch.get().toString());
    verify(traceSegment).setTagTop(ASM_KEEP_TAG, true);
    verify(traceSegment).setTagTop(TRACE_SOURCE_TAG, ProductTraceSource.ASM);
    verify(reqCtx).getOrCreateMetaStructTop(eq(STACK_META_STRUCT_KEY), any());
    assertStackTrace(stackTraceBatch, vulnerability);
    verifyNoMoreInteractions(traceSegment, reqCtx);
  }

  @Test
  @WithConfig(key = IAST_STACKTRACE_ENABLED_DEPRECATED, value = "false")
  void vulnerabilityReportingWithoutStack() throws IOException, JSONException {
    // given
    Reporter reporter = new Reporter();
    TraceSegment traceSegment = mock(TraceSegment.class);
    IastRequestContext ctx = new IastRequestContext(noOpTaintedObjects());
    RequestContext reqCtx = mock(RequestContext.class);
    long spanId = 123456;
    when(reqCtx.getData(IAST)).thenReturn(ctx);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    AtomicReference<Object> batch = recordIastData(traceSegment);

    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.getSpanId()).thenReturn(spanId);

    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 1), new Evidence("MD5"));
    // when
    reporter.report(span, vulnerability);
    // then
    verify(traceSegment).getDataTop(IAST_TAG);
    verify(traceSegment).setDataTop(eq(IAST_TAG), any());
    assertJsonResource(
        getClass(),
        "reporter-one-vulnerability-without-stack.json",
        batch.get().toString()
    );
    verify(traceSegment).setTagTop(ASM_KEEP_TAG, true);
    verify(traceSegment).setTagTop(TRACE_SOURCE_TAG, ProductTraceSource.ASM);
    verifyNoMoreInteractions(traceSegment);
  }

  @Test
  void twoVulnerabilities() throws IOException, JSONException {
    // given
    Reporter reporter = new Reporter();
    TraceSegment traceSegment = mock(TraceSegment.class);
    IastRequestContext ctx = new IastRequestContext(noOpTaintedObjects());
    RequestContext reqCtx = mock(RequestContext.class);
    long spanId = 123456;
    AtomicReference<Object> batch = recordIastData(traceSegment);
    Map<String, List<StackTraceEvent>> stackTraceBatch = new ConcurrentHashMap<>();

    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.getSpanId()).thenReturn(spanId);

    Vulnerability vulnerability1 =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 1), new Evidence("MD5"));
    Vulnerability vulnerability2 =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 2), new Evidence("MD4"));
    when(reqCtx.getData(IAST)).thenReturn(ctx);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    doReturn(stackTraceBatch).when(reqCtx).getOrCreateMetaStructTop(
        eq(STACK_META_STRUCT_KEY),
        any()
    );
    // when
    reporter.report(span, vulnerability1);
    reporter.report(span, vulnerability2);
    // then
    verify(reqCtx).getData(IAST);
    verify(reqCtx, times(2)).getTraceSegment();
    // first vulnerability
    verify(traceSegment).setDataTop(eq(IAST_TAG), any());
    verify(reqCtx, times(2)).getOrCreateMetaStructTop(eq(STACK_META_STRUCT_KEY), any());
    // second vulnerability: the batch created by the first one is returned
    verify(traceSegment, times(2)).getDataTop(IAST_TAG);
    assertJsonResource(getClass(), "reporter-two-vulnerabilities.json", batch.get().toString());
    verify(traceSegment).setTagTop(ASM_KEEP_TAG, true);
    verify(traceSegment).setTagTop(TRACE_SOURCE_TAG, ProductTraceSource.ASM);
    assertStackTrace(stackTraceBatch, vulnerability1, vulnerability2);
    verifyNoMoreInteractions(traceSegment, reqCtx);
  }

  @TableTest({
    "scenario                    | spanlessVulnerability       | hashServiceName",
    "WEAK_HASH                   | WEAK_HASH                   | false          ",
    "INSECURE_COOKIE             | INSECURE_COOKIE             | false          ",
    "XCONTENTTYPE_HEADER_MISSING | XCONTENTTYPE_HEADER_MISSING | true           "
  })
  void nullSpanCreatesANewOneBeforeReporting(
      SpanlessVulnerability spanlessVulnerability,
      boolean hashServiceName
  ) {
    // given
    TracerAPI tracerAPI = mock(TracerAPI.class);
    AgentTracer.forceRegister(tracerAPI);
    long spanId = 12345L;
    String serviceName = "service-name";
    AgentSpan span = mock(AgentSpan.class);
    ContextScope scope = mock(ContextScope.class);
    IastRequestContext ctx = new IastRequestContext(noOpTaintedObjects());
    RequestContext reqCtx = mock(RequestContext.class);
    when(reqCtx.getData(IAST)).thenReturn(ctx);
    // the Spock stub answered a dummy trace segment data: the vulnerability is attached to no batch
    TraceSegment traceSegment = mock(TraceSegment.class);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    when(traceSegment.getDataTop(IAST_TAG)).thenReturn(new Object());
    Reporter reporter = new Reporter();
    Vulnerability vulnerability = spanlessVulnerability.build();
    long hash = vulnerability.getHash();
    when(tracerAPI.startSpan(eq("iast"), eq("vulnerability"), any(AgentSpanContext.class)))
      .thenReturn(span);
    when(tracerAPI.activateSpan(span)).thenReturn(scope);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.setSpanType(InternalSpanTypes.VULNERABILITY)).thenReturn(span);
    when(span.getServiceName()).thenReturn(serviceName);
    when(span.getSpanId()).thenReturn(spanId);
    // when
    reporter.report(null, vulnerability);
    // then
    verify(tracerAPI).startSpan(eq("iast"), eq("vulnerability"), any(AgentSpanContext.class));
    verify(tracerAPI).activateSpan(span);
    verify(span).getRequestContext();
    verify(span).setSpanType(InternalSpanTypes.VULNERABILITY);
    verify(span).setTag(IAST_ENABLED_TAG, (Object) 1);
    verify(span).getServiceName();
    verify(span).getSpanId();
    verify(span).finish();
    verify(scope).close();
    verifyNoMoreInteractions(tracerAPI, span, scope);
    // when
    long newSpanId = vulnerability.getLocation().getSpanId();
    String newServiceName = vulnerability.getLocation().getServiceName();
    long newHash = vulnerability.getHash();
    // then
    assertEquals(serviceName, newServiceName);
    assertEquals(spanId, newSpanId);
    if (hashServiceName) {
      assertNotEquals(hash, newHash);
    } else {
      assertEquals(hash, newHash);
    }
  }

  @Test
  void noSpansAreCreateIfDuplicatesAreReported() {
    // given
    TracerAPI tracerAPI = mock(TracerAPI.class);
    AgentTracer.forceRegister(tracerAPI);
    Reporter reporter = new Reporter(vulnerability -> true);
    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(null, 1), new Evidence("MD5"));
    // when
    reporter.report(null, vulnerability);
    // then
    verifyNoInteractions(tracerAPI);
  }

  @Test
  void nullRequestContextDoesNotThrow() {
    // given
    Reporter reporter = new Reporter();
    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(null);
    when(span.getSpanId()).thenReturn(12345L);
    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(null, 1), new Evidence("MD5"));
    // when
    reporter.report(span, vulnerability);
    // then
    verify(span).getRequestContext();
    verifyNoMoreInteractions(span);
  }

  @Test
  void nullIastRequestContextAlsoIsAbleToSendVulnerabilities() {
    // given
    Reporter reporter = new Reporter();
    RequestContext reqCtx = mock(RequestContext.class);
    long spanId = 123456;
    TraceSegment traceSegment = mock(TraceSegment.class);
    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.getSpanId()).thenReturn(spanId);
    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 1), new Evidence("MD5"));
    // building the location reads the span: only count the interactions of the report
    clearInvocations(span);
    when(reqCtx.getData(IAST)).thenReturn(null);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    doReturn(new ConcurrentHashMap<>())
      .when(reqCtx)
      .getOrCreateMetaStructTop(eq(STACK_META_STRUCT_KEY), any());
    // when
    reporter.report(span, vulnerability);
    // then
    // first time to build the batch vulnerability, second time to build the stack trace
    verify(span, times(2)).getRequestContext();
    verify(reqCtx).getData(IAST);
    verify(reqCtx).getTraceSegment();
    verify(traceSegment).getDataTop(IAST_TAG);
    verify(traceSegment).setDataTop(eq(IAST_TAG), any(VulnerabilityBatch.class));
    verify(traceSegment).setTagTop(ASM_KEEP_TAG, true);
    verify(traceSegment).setTagTop(TRACE_SOURCE_TAG, ProductTraceSource.ASM);
    verify(traceSegment).setTagTop(IAST_ENABLED_TAG, 1);
    verify(reqCtx).getOrCreateMetaStructTop(eq(STACK_META_STRUCT_KEY), any());
    verifyNoMoreInteractions(span, reqCtx, traceSegment);
  }

  @Test
  void vulnerabilitiesWithSameTypeAndLocationAreEquals() {
    // given
    AgentSpan span1 = mock(AgentSpan.class);
    when(span1.getSpanId()).thenReturn(123456L);
    Vulnerability vulnerability1 =
        new Vulnerability(
            VulnerabilityType.WEAK_HASH,
            stackLocation(span1, 1),
            new Evidence("GOOD")
    );
    AgentSpan span2 = mock(AgentSpan.class);
    when(span2.getSpanId()).thenReturn(7890L);
    Vulnerability vulnerability2 =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span2, 1), new Evidence("BAD"));
    // expect
    assertEquals(vulnerability1, vulnerability2);
  }

  @Test
  void vulnerabilitiesWithSameTypeAndDifferentLocationAreNotEquals() {
    // given
    AgentSpan span1 = mock(AgentSpan.class);
    when(span1.getSpanId()).thenReturn(123456L);
    Vulnerability vulnerability1 =
        new Vulnerability(
            VulnerabilityType.WEAK_HASH,
            stackLocation(span1, 1),
            new Evidence("GOOD")
    );
    AgentSpan span2 = mock(AgentSpan.class);
    when(span2.getSpanId()).thenReturn(7890L);
    Vulnerability vulnerability2 =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span2, 2), new Evidence("BAD"));
    // expect
    assertNotEquals(vulnerability1, vulnerability2);
  }

  @Test
  @WithConfig(key = IAST_DEDUPLICATION_ENABLED, value = "true")
  void reporterWhenDeduplicationIsEnabledPreventsDuplicates() {
    // given
    Reporter reporter = new Reporter();
    VulnerabilityBatch batch = new VulnerabilityBatch();
    AgentSpan span = spanWithBatch(batch);
    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 1), new Evidence("GOOD"));
    // when: first time a vulnerability is reported
    reporter.report(span, vulnerability);
    // then
    assertEquals(1, batch.getVulnerabilities().size());
    // when: second time the a vulnerability is reported
    reporter.report(span, vulnerability);
    // then
    assertEquals(1, batch.getVulnerabilities().size());
  }

  @Test
  @WithConfig(key = IAST_DEDUPLICATION_ENABLED, value = "false")
  void reporterWhenDeduplicationIsDisabledDoesNotPreventDuplicates() {
    // given
    Reporter reporter = new Reporter();
    VulnerabilityBatch batch = new VulnerabilityBatch();
    AgentSpan span = spanWithBatch(batch);
    Vulnerability vulnerability =
        new Vulnerability(VulnerabilityType.WEAK_HASH, stackLocation(span, 1), new Evidence("GOOD"));
    // when: first time a vulnerability is reported
    reporter.report(span, vulnerability);
    // then
    assertEquals(1, batch.getVulnerabilities().size());
    // when: second time the a vulnerability is reported
    reporter.report(span, vulnerability);
    // then
    assertEquals(2, batch.getVulnerabilities().size());
  }

  @Test
  @WithConfig(key = IAST_DEDUPLICATION_ENABLED, value = "true")
  void reporterWhenDeduplicationIsEnabledClearsTheCacheAfter1000DifferentVulnerabilities() {
    // given
    int maxSize = Reporter.HashBasedDeduplication.DEFAULT_MAX_SIZE;
    Reporter reporter = new Reporter();
    VulnerabilityBatch batch = new VulnerabilityBatch();
    AgentSpan span = spanWithBatch(batch);
    // when: the deduplication cache is filled for the first time
    for (int index = 0; index < maxSize; index++) {
      reporter.report(span, indexedVulnerability(span, index));
    }
    // then: all vulnerabilities are reported
    assertEquals(maxSize, batch.getVulnerabilities().size());
    // when: duplicated vulnerabilities are checked
    for (int index = 0; index < maxSize; index++) {
      reporter.report(span, indexedVulnerability(span, index));
    }
    // then: no vulnerabilities are reported
    assertEquals(maxSize, batch.getVulnerabilities().size());
    // when: a new vulnerability pops up
    reporter.report(span, indexedVulnerability(span, maxSize));
    for (int index = 0; index < maxSize; index++) {
      reporter.report(span, indexedVulnerability(span, index));
    }
    // then: the new vulnerability is reported and the cache cleared
    assertEquals(2 * maxSize + 1, batch.getVulnerabilities().size());
  }

  @Test
  void testHashBasedDeduplicationUnderConcurrency() throws InterruptedException {
    // given
    ExecutorService executors = Executors.newCachedThreadPool();
    int size = 32;
    CountDownLatch latch = new CountDownLatch(size);
    // maximum of 4 hashes
    Reporter.HashBasedDeduplication predicate = new Reporter.HashBasedDeduplication(size >> 3, null);
    Reporter reporter = new Reporter(vulnerability -> {
      latch.countDown();
      return predicate.test(vulnerability);
    });
    VulnerabilityBatch batch = new VulnerabilityBatch();
    AgentSpan span = spanWithBatch(batch);
    // when: a few duplicates are reported in a concurrent scenario
    for (int index = 0; index <= size; index++) {
      int vulnerabilityIndex = index % 16;
      // 8 different vuls
      executors.execute(() -> reporter.report(span, indexedVulnerability(span, vulnerabilityIndex)));
    }
    // then: there are vulnerabilities reported
    executors.shutdown();
    assertTrue(executors.awaitTermination(5, SECONDS));
    assertTrue(executors.isTerminated());
    assertTrue(batch.getVulnerabilities().size() >= 8);
  }

  @Test
  void cacheResetIsScheduled() {
    // given
    AgentTaskScheduler scheduler = mock(AgentTaskScheduler.class);
    // when
    new Reporter(Config.get(), scheduler);
    // then: there are vulnerabilities reported
    verify(scheduler).scheduleAtFixedRate(any(Runnable.class), eq(1L), eq(1L), eq(HOURS));
    verifyNoMoreInteractions(scheduler);
  }

  @Test
  void reporterWhenVulnerabilityIsNoDeduplicableDoesNotPreventDuplicates() {
    // given
    Reporter reporter = new Reporter();
    VulnerabilityBatch batch = new VulnerabilityBatch();
    AgentSpan span = spanWithBatch(batch);
    Vulnerability vulnerability = new Vulnerability(
        VulnerabilityType.SESSION_REWRITING,
        Location.forSpan(span),
        new Evidence("SESSION_REWRITING")
    );
    // when: first time a vulnerability is reported
    reporter.report(span, vulnerability);
    // then
    assertEquals(1, batch.getVulnerabilities().size());
    // when: second time the a vulnerability is reported
    reporter.report(span, vulnerability);
    // then
    assertEquals(2, batch.getVulnerabilities().size());
  }

  @Test
  void twoCookieVulnerabilitiesThatShareLocationShareStackIdAndOnlyGenerateOneStack()
      throws IOException,
      JSONException {
    // given
    Reporter reporter = new Reporter();
    TraceSegment traceSegment = mock(TraceSegment.class);
    IastRequestContext ctx = new IastRequestContext(noOpTaintedObjects());
    RequestContext reqCtx = mock(RequestContext.class);
    long spanId = 123456;
    AtomicReference<Object> batch = recordIastData(traceSegment);
    Map<String, List<StackTraceEvent>> stackTraceBatch = new ConcurrentHashMap<>();

    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.getSpanId()).thenReturn(spanId);

    Location location = stackLocation(span, 1);

    Vulnerability vulnerability1 =
        new Vulnerability(VulnerabilityType.INSECURE_COOKIE, location, new Evidence("JSESSIONID"));
    Vulnerability vulnerability2 =
        new Vulnerability(
            VulnerabilityType.NO_SAMESITE_COOKIE,
            location,
            new Evidence("JSESSIONID")
    );
    when(reqCtx.getData(IAST)).thenReturn(ctx);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    doReturn(stackTraceBatch).when(reqCtx).getOrCreateMetaStructTop(
        eq(STACK_META_STRUCT_KEY),
        any()
    );
    // when
    reporter.report(span, vulnerability1);
    reporter.report(span, vulnerability2);
    // then
    verify(reqCtx).getData(IAST);
    verify(reqCtx, times(2)).getTraceSegment();
    // first vulnerability
    verify(traceSegment).setDataTop(eq(IAST_TAG), any());
    verify(reqCtx).getOrCreateMetaStructTop(eq(STACK_META_STRUCT_KEY), any());
    // second vulnerability: the batch created by the first one is returned
    verify(traceSegment, times(2)).getDataTop(IAST_TAG);
    assertJsonResource(
        getClass(),
        "reporter-two-cookie-vulnerabilities.json",
        batch.get().toString()
    );
    verify(traceSegment).setTagTop(ASM_KEEP_TAG, true);
    verify(traceSegment).setTagTop(TRACE_SOURCE_TAG, ProductTraceSource.ASM);
    assertEquals(1, stackTraceBatch.get("vulnerability").size());
    verifyNoMoreInteractions(traceSegment, reqCtx);
  }

  /**
   * Makes {@code traceSegment} keep the IAST data it receives and answer it back, so the first
   * report creates the batch and the following ones reuse it.
   */
  private static AtomicReference<Object> recordIastData(TraceSegment traceSegment) {
    AtomicReference<Object> data = new AtomicReference<>();
    when(traceSegment.getDataTop(IAST_TAG)).thenAnswer(invocation -> data.get());
    doAnswer(invocation -> {
      data.set(invocation.getArgument(1));
      return null;
    }).when(traceSegment).setDataTop(eq(IAST_TAG), any());
    return data;
  }

  private static AgentSpan spanWithBatch(VulnerabilityBatch batch) {
    TraceSegment traceSegment = mock(TraceSegment.class);
    when(traceSegment.getDataTop(IAST_TAG)).thenReturn(batch);
    IastRequestContext ctx = mock(IastRequestContext.class);
    when(ctx.getVulnerabilityBatch()).thenReturn(batch);
    RequestContext reqCtx = mock(RequestContext.class);
    when(reqCtx.getData(IAST)).thenReturn(ctx);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    doReturn(new ConcurrentHashMap<>())
      .when(reqCtx)
      .getOrCreateMetaStructTop(eq(STACK_META_STRUCT_KEY), any());
    long spanId = 123456;
    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(reqCtx);
    when(span.getSpanId()).thenReturn(spanId);
    return span;
  }

  private static Location stackLocation(AgentSpan span, int line) {
    return Location.forSpanAndStack(span, new StackTraceElement("foo", "foo", "foo", line));
  }

  private static Vulnerability indexedVulnerability(AgentSpan span, int index) {
    String name = String.valueOf(index);
    return new Vulnerability(
        VulnerabilityType.WEAK_HASH,
        Location.forSpanAndStack(span, new StackTraceElement(name, name, name, index)),
        new Evidence("GOOD")
    );
  }

  private static void assertStackTrace(
      Map<String, List<StackTraceEvent>> batch,
      Vulnerability... vulnerabilities
  ) {
    List<StackTraceEvent> events = batch.get("vulnerability");
    assertEquals(vulnerabilities.length, events.size());
    StackTraceEvent currentStackTrace = null;
    for (Vulnerability vulnerability : vulnerabilities) {
      for (StackTraceEvent event : events) {
        if (Objects.equals(event.getId(), vulnerability.getLocation().getStackId())) {
          currentStackTrace = event;
          break;
        }
      }
    }
    assertNotNull(currentStackTrace);
    assertEquals("java", currentStackTrace.getLanguage());
    assertNotNull(currentStackTrace.getFrames());
  }
}
