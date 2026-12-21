package com.datadog.appsec.ddwaf;

import static com.datadog.appsec.event.data.KnownAddresses.HEADERS_NO_COOKIES;
import static com.datadog.appsec.event.data.KnownAddresses.USER_ID;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datadog.appsec.config.AppSecModuleConfigurer;
import com.datadog.appsec.config.TraceSegmentPostProcessor;
import com.datadog.appsec.event.ChangeableFlow;
import com.datadog.appsec.event.DataListener;
import com.datadog.appsec.event.data.CaseInsensitiveMap;
import com.datadog.appsec.event.data.DataBundle;
import com.datadog.appsec.event.data.MapDataBundle;
import com.datadog.appsec.gateway.AppSecRequestContext;
import com.datadog.appsec.gateway.GatewayContext;
import com.datadog.ddwaf.WafBuilder;
import com.datadog.ddwaf.WafContext;
import com.datadog.ddwaf.WafHandle;
import com.squareup.moshi.Moshi;
import com.squareup.moshi.Types;
import datadog.trace.api.telemetry.RuleType;
import datadog.trace.api.telemetry.WafMetricCollector;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okio.Okio;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/** Tests WAF context creation and reuse across handle replacement. */
class WAFModuleHandleReloadRaceTest {
  private WafHandle initialHandle;
  private WafBuilder builder;
  private WAFModule module;
  private final AppSecRequestContext request = mock(AppSecRequestContext.class);
  private final WafMetricCollector metrics = mock(WafMetricCollector.class);
  private WafMetricCollector originalMetrics;
  private AppSecModuleConfigurer.SubconfigListener listener;
  private DataListener callback;

  @BeforeEach
  void setup() throws Exception {
    originalMetrics = WafMetricCollector.get();
    assertTrue(WafInitialization.ONLINE);
    WafMetricCollector.INSTANCE = metrics;
    builder = new WafBuilder();
    loadConfig("/test_multi_config.json");
    module = new WAFModule();
    module.setWafBuilder(builder);
    module.config(
        new AppSecModuleConfigurer() {
          @Override
          public void addSubConfigListener(
              String key, AppSecModuleConfigurer.SubconfigListener value) {
            listener = value;
          }

          @Override
          public void addTraceSegmentPostProcessor(TraceSegmentPostProcessor interceptor) {}
        });
    callback = module.getDataSubscriptions().iterator().next();
    initialHandle = currentHandle();
  }

  private void loadConfig(String resource) throws Exception {
    try (InputStream stream = getClass().getResourceAsStream(resource)) {
      Map<String, Object> config =
          new Moshi.Builder()
              .build()
              .<Map<String, Object>>adapter(
                  Types.newParameterizedType(Map.class, String.class, Object.class))
              .fromJson(Okio.buffer(Okio.source(stream)));
      builder.addOrUpdateConfig("test", config);
    }
  }

  private WafHandle currentHandle() throws Exception {
    Field referenceField = WAFModule.class.getDeclaredField("ctxAndAddresses");
    referenceField.setAccessible(true);
    Object snapshot = ((AtomicReference<?>) referenceField.get(module)).get();
    Field field = snapshot.getClass().getDeclaredField("ctx");
    field.setAccessible(true);
    return (WafHandle) field.get(snapshot);
  }

  @AfterEach
  void cleanup() throws Exception {
    WafMetricCollector.INSTANCE = originalMetrics;
    if (module != null) {
      currentHandle().close();
    }
    if (builder != null) {
      builder.close();
    }
  }

  private void reload() throws Exception {
    listener.onNewSubconfig(null, AppSecModuleConfigurer.Reconfiguration.NOOP);
  }

  private void evaluate() {
    evaluate(request, new GatewayContext(false));
  }

  private void evaluate(AppSecRequestContext requestContext, GatewayContext gatewayContext) {
    evaluate(requestContext, gatewayContext, MapDataBundle.ofDelegate(emptyMap()));
  }

  private ChangeableFlow evaluate(
      AppSecRequestContext requestContext, GatewayContext gatewayContext, DataBundle data) {
    ChangeableFlow flow = new ChangeableFlow();
    callback.onDataAvailable(flow, requestContext, data, gatewayContext);
    return flow;
  }

  @Test
  void retriesWithTheReplacementWhenContextCreationRejectsTheRetiredHandle() throws Exception {
    AppSecRequestContext requestContext = spy(new AppSecRequestContext());
    CountDownLatch creating = new CountDownLatch(1);
    CountDownLatch replaced = new CountDownLatch(1);
    GatewayContext rasp = new GatewayContext(false, RuleType.SQL_INJECTION);
    doAnswer(
            invocation -> {
              creating.countDown();
              assertTrue(replaced.await(10, TimeUnit.SECONDS));
              return invocation.callRealMethod();
            })
        .when(requestContext)
        .getOrCreateWafContext(eq(initialHandle), anyBoolean(), eq(true));
    FutureTask<ChangeableFlow> evaluation =
        new FutureTask<>(
            () -> evaluate(requestContext, rasp, MapDataBundle.of(USER_ID, "user-to-block-1")));
    Thread thread = new Thread(evaluation, "waf-context-creation-test");
    thread.start();
    try {
      assertTrue(creating.await(10, TimeUnit.SECONDS));
      // Only the replacement knows about USER_ID, so blocking also checks the retried snapshot.
      loadConfig("/rules_with_data_config.json");
      reload();
      WafHandle replacement = currentHandle();
      assertNotSame(initialHandle, replacement);
      assertFalse(initialHandle.isOnline());
      replaced.countDown();

      assertTrue(evaluation.get(10, TimeUnit.SECONDS).isBlocking());
      InOrder creationOrder = inOrder(requestContext);
      creationOrder.verify(requestContext).getOrCreateWafContext(initialHandle, true, true);
      creationOrder.verify(requestContext).getOrCreateWafContext(replacement, true, true);
      assertEquals(1, requestContext.getRaspMetricsCounter().get());
      verify(metrics).raspRuleEval(rasp.raspRuleType);
      verify(metrics, never()).raspRuleSkipped(rasp.raspRuleType);
      verify(metrics, never()).raspErrorCode(eq(rasp.raspRuleType), anyInt());
      verify(metrics, never()).wafContextClosedRace();
    } finally {
      replaced.countDown();
      thread.join(10000);
      requestContext.closeWafContext();
    }
  }

  @Test
  void propagatesHandleRejectionWhenThereIsNoReplacement() throws Exception {
    initialHandle.close();
    IllegalStateException rejection =
        assertThrows(IllegalStateException.class, () -> new WafContext(initialHandle));
    when(request.getOrCreateWafContext(eq(initialHandle), anyBoolean(), anyBoolean()))
        .thenThrow(rejection)
        .thenThrow(new AssertionError("must not retry the same handle"));

    assertSame(rejection, assertThrows(IllegalStateException.class, this::evaluate));
  }

  @Test
  void propagatesUnrelatedCreationFailureEvenIfTheHandleWasReplaced() {
    IllegalStateException failure = new IllegalStateException("unexpected creation failure");
    when(request.getOrCreateWafContext(eq(initialHandle), anyBoolean(), anyBoolean()))
        .thenAnswer(invocation -> {
          reload();
          throw failure;
        });

    assertSame(failure, assertThrows(IllegalStateException.class, this::evaluate));
    verify(request).getOrCreateWafContext(any(), anyBoolean(), anyBoolean());
  }

  @Test
  void doesNotCreateAContextForARequestClosedAfterTheClosedCheck() {
    AppSecRequestContext requestContext = spy(new AppSecRequestContext());
    evaluate(requestContext, new GatewayContext(false));
    assertNotNull(requestContext.getWafContextIfReady(true, false));
    // close between onDataAvailable's isWafContextClosed() check and the ready-context read
    doAnswer(
            invocation -> {
              Object open = invocation.callRealMethod();
              requestContext.closeWafContext();
              return open;
            })
        .when(requestContext)
        .isWafContextClosed();

    evaluate(requestContext, new GatewayContext(false));

    verify(requestContext, times(2)).getOrCreateWafContext(any(), anyBoolean(), anyBoolean());
    assertTrue(requestContext.isWafContextClosed());
    assertNull(requestContext.getWafContextIfReady(false, false));
    verify(requestContext, never()).setWafErrors();
  }

  @Test
  void skipsAReadyContextClosedBeforeItRuns() throws Exception {
    WafContext closed = new WafContext(currentHandle());
    closed.close();
    when(request.getWafContextIfReady(anyBoolean(), anyBoolean())).thenReturn(closed);
    // open at onDataAvailable's fast check, closed by the time the run fails
    when(request.isWafContextClosed()).thenReturn(false, true);

    evaluate();

    verify(request, never()).getOrCreateWafContext(any(), anyBoolean(), anyBoolean());
    verify(request, never()).setWafErrors();
  }

  @Test
  void firstRaspCallCreatesRaspMetricsThenUsesTheReadyContext() {
    AppSecRequestContext requestContext = spy(new AppSecRequestContext());
    GatewayContext rasp = new GatewayContext(false, RuleType.SQL_INJECTION);
    try {
      evaluate(requestContext, new GatewayContext(false));
      WafContext created = requestContext.getWafContextIfReady(true, false);
      assertNotNull(created);
      assertNull(requestContext.getRaspMetrics());

      evaluate(requestContext, rasp);
      evaluate(requestContext, rasp);

      verify(requestContext, times(1)).getOrCreateWafContext(any(), eq(true), eq(true));
      assertNotNull(requestContext.getRaspMetrics());
      assertEquals(2, requestContext.getRaspMetricsCounter().get());
      assertSame(created, requestContext.getWafContextIfReady(true, true));
    } finally {
      requestContext.closeWafContext();
    }
  }

  @Test
  void reusesAnExistingContextAfterTheHandleCloses() throws Exception {
    AppSecRequestContext requestContext = spy(new AppSecRequestContext());
    AppSecRequestContext newRequest = spy(new AppSecRequestContext());
    GatewayContext waf = new GatewayContext(false);
    try {
      evaluate(requestContext, waf);
      WafContext original = requestContext.getWafContextIfReady(true, false);
      assertNotNull(original);

      reload();
      assertFalse(initialHandle.isOnline());

      CaseInsensitiveMap<List<String>> headers = new CaseInsensitiveMap<>();
      headers.put("user-agent", singletonList("Arachni/v0"));
      DataBundle data = MapDataBundle.of(HEADERS_NO_COOKIES, headers);
      assertTrue(evaluate(requestContext, waf, data).isBlocking());
      assertSame(original, requestContext.getWafContextIfReady(true, false));
      verify(requestContext).getOrCreateWafContext(any(), eq(true), eq(false));

      assertTrue(evaluate(newRequest, waf, data).isBlocking());
      verify(newRequest).getOrCreateWafContext(currentHandle(), true, false);
    } finally {
      requestContext.closeWafContext();
      newRequest.closeWafContext();
    }
  }
}
