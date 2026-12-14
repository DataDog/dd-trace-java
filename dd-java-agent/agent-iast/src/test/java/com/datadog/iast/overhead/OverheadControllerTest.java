package com.datadog.iast.overhead;

import static com.datadog.iast.model.VulnerabilityType.SQL_INJECTION;
import static com.datadog.iast.model.VulnerabilityType.WEAK_CIPHER;
import static com.datadog.iast.model.VulnerabilityType.WEAK_HASH;
import static com.datadog.iast.overhead.Operations.REPORT_VULNERABILITY;
import static com.datadog.iast.overhead.OverheadContext.globalMap;
import static com.datadog.iast.overhead.OverheadTestHelper.newCounters;
import static datadog.trace.api.config.IastConfig.IAST_REQUEST_SAMPLING;
import static datadog.trace.api.iast.IastDetectionMode.UNLIMITED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastRequestContext;
import com.datadog.iast.overhead.OverheadController.OverheadControllerImpl;
import com.datadog.iast.taint.TaintedMap;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.AgentTaskScheduler;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.params.converter.ArgumentConversionException;
import org.junit.jupiter.params.converter.ArgumentConverter;
import org.junit.jupiter.params.converter.ConvertWith;
import org.tabletest.junit.TableTest;

class OverheadControllerTest extends DDJavaSpecification {

  // globalMap is static: keep it clean between this class and other test classes
  @BeforeEach
  @AfterEach
  void cleanup() {
    globalMap.clear();
  }

  @TableTest({
    "scenario              | samplingPct | requests | expectedSampledRequests",
    "default sampling      | DEFAULT     | 100      | 33                     ",
    "33% of 100 requests   | 33          | 100      | 33                     ",
    "33% of 10 requests    | 33          | 10       | 3                      ",
    "33% of 9 requests     | 33          | 9        | 3                      ",
    "50% of 100 requests   | 50          | 100      | 50                     ",
    "50% of 10 requests    | 50          | 10       | 5                      ",
    "100% of 1 request     | 100         | 1        | 1                      ",
    "100% of 100 requests  | 100         | 100      | 100                    ",
    "200% of 100 requests  | 200         | 100      | 100                    ",
    "1000% of 100 requests | 1000        | 100      | 100                    ",
    "0% of 100 requests    | 0           | 100      | 100                    ",
    "51% of 100 requests   | 51          | 100      | 51                     ",
    "99% of 100 requests   | 99          | 100      | 99                     "
  })
  void requestSampling(
      @ConvertWith(SamplingConverter.class) float samplingPct,
      int requests,
      int expectedSampledRequests) {
    // given: Set the request sampling percentage
    Config config = spy(Config.get());
    doReturn(samplingPct).when(config).getIastRequestSampling();
    OverheadController overheadController = OverheadController.build(config, taskScheduler());

    // when:
    int sampledRequests = 0;
    for (int index = 0; index < requests; index++) {
      if (overheadController.acquireRequest()) {
        sampledRequests += 1;
        overheadController.releaseRequest();
      }
    }

    // then:
    assertEquals(expectedSampledRequests, sampledRequests);
  }

  @Test
  void noMoreThanTwoRequestCanBeAcquiredConcurrently() {
    // given: Set sampling to 100%
    Config config = spy(Config.get());
    doReturn(100f).when(config).getIastRequestSampling();
    int maxRequests = config.getIastMaxConcurrentRequests();
    OverheadController overheadController = OverheadController.build(config, taskScheduler());

    // when: Acquire max concurrent requests
    assertTrue(maxRequests > 0);
    int acquired = acquireRequests(overheadController, maxRequests);

    // then: All of them are acquired
    assertEquals(maxRequests, acquired);

    // when: Requests arrive over concurrency limit
    int extraAcquired = acquireRequests(overheadController, maxRequests);

    // then: None of them is acquired
    assertEquals(0, extraAcquired);
  }

  @Test
  void unlimitedConcurrentRequests() {
    // given: Set sampling to 100%
    Config config = spy(Config.get());
    doReturn(100f).when(config).getIastRequestSampling();
    doReturn(UNLIMITED).when(config).getIastMaxConcurrentRequests();
    OverheadController overheadController = OverheadController.build(config, taskScheduler());

    // when: Acquire max concurrent requests
    int acquired = acquireRequests(overheadController, 1_000_000);

    // then: All of them are acquired
    assertEquals(1_000_000, acquired);
  }

  @Test
  void getContextDefaultsToGlobalContextIfSpanIsNull() {
    // given:
    OverheadControllerImpl overheadController = buildImpl();

    // when:
    OverheadContext context = overheadController.getContext(null);

    // then:
    assertSame(overheadController.globalContext, context);
  }

  @Test
  void getContextDefaultsToRequestContextIfSpanIsNull() {
    // given:
    OverheadControllerImpl overheadController = buildImpl();
    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(null);

    // when:
    OverheadContext context = overheadController.getContext(span);

    // then:
    assertSame(overheadController.globalContext, context);
  }

  @Test
  void getContextReturnsNullIfThereIsNoIastRequestContext() {
    // given:
    OverheadControllerImpl overheadController = buildImpl();
    AgentSpan span = spanWithNoIastRequest();

    // when:
    OverheadContext context = overheadController.getContext(span);

    // then:
    assertNull(context);
  }

  @Test
  void getContextReturnsSpecificOverheadContextForIastRequestContext() {
    // given:
    OverheadControllerImpl overheadController = buildImpl();
    OverheadContext overheadContext = mock(OverheadContext.class);
    IastRequestContext iastRequestContext = mock(IastRequestContext.class);
    when(iastRequestContext.getOverheadContext()).thenReturn(overheadContext);
    AgentSpan span = spanWithIastRequestContext(iastRequestContext);

    // when:
    OverheadContext context = overheadController.getContext(span);

    // then:
    assertSame(overheadContext, context);
  }

  @Test
  void ifNoContextAvailableOperationsHasNotQuota() {
    // given:
    OverheadController overheadController = OverheadController.build(Config.get(), taskScheduler());
    AgentSpan span = spanWithNoIastRequest();

    // when:
    boolean hasQuota = overheadController.hasQuota(REPORT_VULNERABILITY, span);

    // then:
    assertFalse(hasQuota);
  }

  @Test
  void onlyTwoReportVulnerabilityOperationsCanBeConsumedInAOverheadContextInstance() {
    // given:
    OverheadController overheadController = OverheadController.build(Config.get(), taskScheduler());
    AgentSpan span = spanWithOverheadContext();

    // when:
    boolean hasQuota1 = overheadController.hasQuota(REPORT_VULNERABILITY, span);

    // then:
    assertTrue(hasQuota1);

    // when:
    boolean consumedQuota1 = overheadController.consumeQuota(REPORT_VULNERABILITY, span);
    boolean consumedQuota2 = overheadController.consumeQuota(REPORT_VULNERABILITY, span);
    boolean consumedQuota3 = overheadController.consumeQuota(REPORT_VULNERABILITY, span);

    // then:
    assertTrue(consumedQuota1);
    assertTrue(consumedQuota2);
    assertFalse(consumedQuota3);

    // when:
    boolean hasQuota2 = overheadController.hasQuota(REPORT_VULNERABILITY, span);

    // then:
    assertFalse(hasQuota2);
  }

  @Test
  void availableRequestsAlwaysEndsUpAtMax() throws Exception {
    // setup:
    OverheadControllerImpl overheadController = buildImpl();
    int threadCount = 32;
    int iterations = 50000;
    ExecutorService executorService = Executors.newFixedThreadPool(threadCount);
    try {
      CountDownLatch startLatch = new CountDownLatch(threadCount);
      Semaphore semaphore = new Semaphore(Config.get().getIastMaxConcurrentRequests());

      // when:
      List<Future<boolean[]>> futures = new ArrayList<>();
      for (int thread = 0; thread <= threadCount; thread++) {
        futures.add(
            executorService.submit(() -> {
              startLatch.countDown();
              startLatch.await();
              boolean[] results = new boolean[iterations];
              for (int iteration = 0; iteration < iterations; iteration++) {
                if (overheadController.acquireRequest()) {
                  results[iteration] = true;
                  assertTrue(semaphore.tryAcquire(), "Could not acquire semaphore");
                  semaphore.release();
                  overheadController.releaseRequest();
                } else {
                  results[iteration] = false;
                }
              }
              return results;
            }));
      }
      boolean anyRan = false;
      boolean anyNotRan = false;
      for (Future<boolean[]> future : futures) {
        for (boolean result : future.get()) {
          anyRan |= result;
          anyNotRan |= !result;
        }
      }

      // then:
      // At least one request ran.
      assertTrue(anyRan);
      // At least one request did not run.
      assertTrue(anyNotRan);
      // In the final state, there is no consumed available request.
      assertEquals(
          Config.get().getIastMaxConcurrentRequests(),
          overheadController.availableRequests.available());
    } finally {
      // cleanup:
      executorService.shutdown();
    }
  }

  @Test
  @WithConfig(key = IAST_REQUEST_SAMPLING, value = "100")
  void acquireRequestNeverExceedsMaxConcurrentRequestsEvenAfterReset() {
    // setup:
    int maxConcurrentRequests = Config.get().getIastMaxConcurrentRequests();
    int releaseCount = maxConcurrentRequests - 1;
    OverheadController overheadController = OverheadController.build(Config.get(), taskScheduler());

    // when:
    int acquired = acquireRequests(overheadController, maxConcurrentRequests);
    boolean lastAcquired = overheadController.acquireRequest();

    // then:
    assertEquals(maxConcurrentRequests, acquired);
    assertFalse(lastAcquired);

    // when:
    overheadController.reset();
    acquired = acquireRequests(overheadController, maxConcurrentRequests);
    lastAcquired = overheadController.acquireRequest();

    // then:
    assertEquals(0, acquired);
    assertFalse(lastAcquired);

    // when:
    for (int index = 0; index < releaseCount; index++) {
      overheadController.releaseRequest();
    }
    acquired = acquireRequests(overheadController, releaseCount);
    lastAcquired = overheadController.acquireRequest();

    // then:
    assertEquals(releaseCount, acquired);
    assertFalse(lastAcquired);
  }

  @Test
  void maybeSkipVulnerabilityReturnsFalseIfCtxOrTypeIsNull() {
    // given:
    OverheadControllerImpl controller = new OverheadControllerImpl(100f, 10, true, null);
    OverheadContext ctx = mock(OverheadContext.class);
    when(ctx.getRequestMap()).thenReturn(null, new HashMap<>());
    when(ctx.getCopyMap()).thenReturn(null);

    // when: maybeSkipVulnerability returns false if ctx or type is null
    boolean skip1 = controller.maybeSkipVulnerability(null, WEAK_HASH, "GET", "/path");

    // then:
    assertFalse(skip1);

    // when: maybeSkipVulnerability returns false if type is null
    boolean skip2 = controller.maybeSkipVulnerability(ctx, null, "GET", "/path");

    // then:
    assertFalse(skip2);

    // when: maybeSkipVulnerability returns false if ctx.requestMap is null
    boolean skip3 = controller.maybeSkipVulnerability(ctx, null, "GET", "/path");

    // then:
    assertFalse(skip3);

    // when: maybeSkipVulnerability returns false if ctx.requestMap is empty
    boolean skip4 = controller.maybeSkipVulnerability(ctx, WEAK_HASH, "GET", "/path");

    // then:
    assertFalse(skip4);
  }

  @Test
  void maybeSkipVulnerabilityReturnsTrueWhenGlobalCountIsHigher() {
    // given:
    OverheadContext ctx = new OverheadContext(Config.get().getIastVulnerabilitiesPerRequest());
    OverheadControllerImpl controller = new OverheadControllerImpl(100f, 10, true, null);
    // Simulate that in a previous request, GLOBAL has counted 3 SQL_INJECTION for "GET /bar"
    AtomicIntegerArray array = newCounters();
    array.set(SQL_INJECTION.type(), 3);
    globalMap.put("GET /bar", array);

    // when:
    // First occurrence in this request: counter=1, storedCounter=3 ⇒ skip
    boolean skipFirst = controller.maybeSkipVulnerability(ctx, SQL_INJECTION, "GET", "/bar");
    // Second occurrence: requestMap now equals 1 internally, storedCounter=3 still ⇒ skip
    boolean skipSecond = controller.maybeSkipVulnerability(ctx, SQL_INJECTION, "GET", "/bar");
    // Simulate calling a third time: counter in requestMap incremented to 2 ⇒ still 2 < 3 ⇒ skip
    boolean skipThird = controller.maybeSkipVulnerability(ctx, SQL_INJECTION, "GET", "/bar");
    // Fourth time: counter=3, storedCounter=3 ⇒ not skip
    boolean skipFourth = controller.maybeSkipVulnerability(ctx, SQL_INJECTION, "GET", "/bar");

    // then:
    assertTrue(skipFirst);
    assertTrue(skipSecond);
    assertTrue(skipThird);
    assertFalse(skipFourth);

    // when:
    boolean skipPost = controller.maybeSkipVulnerability(ctx, SQL_INJECTION, "POST", "/bar");

    // then:
    assertFalse(skipPost);

    // when:
    boolean skipAnotherEndpoint =
        controller.maybeSkipVulnerability(ctx, SQL_INJECTION, "GET", "/bar2");

    // then:
    assertFalse(skipAnotherEndpoint);
  }

  @Test
  void consumeQuotaGlobalContextPathAlwaysCallsOperationConsumeQuota() {
    // given: An Operation stub that always returns true for both hasQuota and consumeQuota
    OverheadControllerImpl controller = new OverheadControllerImpl(100f, 10, true, null);
    Operation dummyOp = mock(Operation.class);
    // hasQuota won’t matter for global path
    when(dummyOp.hasQuota(any(OverheadContext.class))).thenReturn(false);
    when(dummyOp.consumeQuota(any(OverheadContext.class))).thenReturn(true);

    // expect:
    // Because controller was built with useGlobalAsFallback=true, passing null span yields
    // globalContext
    assertTrue(controller.consumeQuota(dummyOp, null, WEAK_HASH));
  }

  @Test
  void consumeQuotaWhenIastContextPresentAndHasQuotaFalseReturnsFalse() {
    // given:
    // Build a fake span + requestContext + IAST context setup
    OverheadContext localCtx = new OverheadContext(10, false);
    OverheadControllerImpl controller = new OverheadControllerImpl(100f, 10, true, null);
    AgentSpan span = spanWithRoute(newIastRequestContext(localCtx), "POST", "/do");
    Operation op = mock(Operation.class);
    // even though context exists, hasQuota = false
    when(op.hasQuota(localCtx)).thenReturn(false);
    when(op.consumeQuota(localCtx)).thenReturn(true);

    // expect:
    assertFalse(controller.consumeQuota(op, span, WEAK_CIPHER));
  }

  @Test
  void consumeQuotaWhenHasQuotaTrueButMaybeSkipVulnerabilityReturnsTrueReturnsFalse() {
    // given:
    // Prepare local context and global count so that skip logic triggers immediately
    OverheadContext localCtx = new OverheadContext(10, false);
    AtomicIntegerArray array = newCounters();
    array.set(WEAK_CIPHER.type(), 2);
    globalMap.put("PUT /skipme", array);
    OverheadControllerImpl controller = new OverheadControllerImpl(100f, 10, true, null);
    AgentSpan span = spanWithRoute(newIastRequestContext(localCtx), "PUT", "/skipme");
    Operation op = mock(Operation.class);
    when(op.hasQuota(localCtx)).thenReturn(true);
    when(op.consumeQuota(localCtx)).thenReturn(true);

    // expect:
    // First call: maybeSkip sees global=2, request counter=1 ⇒ skip → consumeQuota not called
    assertFalse(controller.consumeQuota(op, span, WEAK_CIPHER));
  }

  @Test
  void consumeQuotaWhenHasQuotaTrueAndSkipFalseCallsConsumeAndReturnsTrue() {
    // given:
    OverheadContext localCtx = new OverheadContext(10, false);
    OverheadControllerImpl controller = new OverheadControllerImpl(100f, 10, true, null);
    AgentSpan span = spanWithRoute(newIastRequestContext(localCtx), "PATCH", "/allow");
    // No globalMap entry for "PATCH /allow", so skip=false on first invocation
    Operation op = mock(Operation.class);
    when(op.hasQuota(localCtx)).thenReturn(true);
    when(op.consumeQuota(localCtx)).thenReturn(true);

    // expect:
    assertTrue(controller.consumeQuota(op, span, WEAK_CIPHER));
  }

  /** Converts a sampling percentage cell, where {@code DEFAULT} is the configured sampling. */
  static class SamplingConverter implements ArgumentConverter {
    @Override
    public Object convert(Object source, ParameterContext context)
        throws ArgumentConversionException {
      String value = source.toString();
      return "DEFAULT".equals(value)
          ? Config.get().getIastRequestSampling()
          : Float.parseFloat(value);
    }
  }

  private static AgentTaskScheduler taskScheduler() {
    return mock(AgentTaskScheduler.class);
  }

  private static OverheadControllerImpl buildImpl() {
    return (OverheadControllerImpl) OverheadController.build(Config.get(), taskScheduler());
  }

  private static int acquireRequests(OverheadController overheadController, int count) {
    int acquired = 0;
    for (int index = 0; index < count; index++) {
      if (overheadController.acquireRequest()) {
        acquired++;
      }
    }
    return acquired;
  }

  private static IastRequestContext newIastRequestContext(OverheadContext overheadContext) {
    return new IastRequestContext(
        TaintedObjects.build(TaintedMap.build(TaintedMap.DEFAULT_CAPACITY)), overheadContext);
  }

  private static AgentSpan spanWithIastRequestContext(IastRequestContext iastRequestContext) {
    RequestContext requestContext = mock(RequestContext.class);
    when(requestContext.getData(RequestContextSlot.IAST)).thenReturn(iastRequestContext);
    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(requestContext);
    return span;
  }

  private static AgentSpan spanWithRoute(
      IastRequestContext iastRequestContext, String method, String route) {
    AgentSpan span = spanWithIastRequestContext(iastRequestContext);
    // return the stub itself for tag lookups
    when(span.getLocalRootSpan()).thenReturn(span);
    when(span.getTag(Tags.HTTP_METHOD)).thenReturn(method);
    when(span.getTag(Tags.HTTP_ROUTE)).thenReturn(route);
    return span;
  }

  private static AgentSpan spanWithOverheadContext() {
    IastRequestContext iastRequestContext = mock(IastRequestContext.class);
    when(iastRequestContext.getOverheadContext())
        .thenReturn(new OverheadContext(Config.get().getIastVulnerabilitiesPerRequest()));
    AgentSpan span = spanWithIastRequestContext(iastRequestContext);
    // Spock stubs answered with a dummy root span without tags
    AgentSpan rootSpan = mock(AgentSpan.class);
    when(span.getLocalRootSpan()).thenReturn(rootSpan);
    return span;
  }

  private static AgentSpan spanWithNoIastRequest() {
    return spanWithIastRequestContext(null);
  }
}
