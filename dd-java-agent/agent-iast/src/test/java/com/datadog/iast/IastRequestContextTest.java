package com.datadog.iast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datadog.iast.model.Range;
import com.datadog.iast.overhead.OverheadContext;
import com.datadog.iast.taint.TaintedMap;
import com.datadog.iast.taint.TaintedObjects;
import datadog.context.Context;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.iast.IastContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class IastRequestContextTest extends DDJavaSpecification {

  private static final AgentTracer.TracerAPI ORIGINAL_TRACER = AgentTracer.get();

  private RequestContext reqCtx;

  private AgentSpan span;

  private AgentTracer.TracerAPI tracer;

  private IastRequestContext.Provider provider;

  @BeforeEach
  void setup() {
    reqCtx = mock(RequestContext.class);
    span = mock(AgentSpan.class);
    lenient().when(span.get(any())).thenCallRealMethod();
    when(span.getSpanId()).thenReturn(123456L);
    when(span.getRequestContext()).thenReturn(reqCtx);
    tracer = mock(AgentTracer.TracerAPI.class);
    when(tracer.currentContext()).thenReturn(span);

    AgentTracer.forceRegister(tracer);
    provider = new IastRequestContext.Provider();
  }

  @AfterEach
  void cleanup() {
    AgentTracer.forceRegister(ORIGINAL_TRACER);
  }

  @Test
  void providerScopesTheContextToARequest() {
    // given
    IastContext initialCtx = provider.buildRequestContext();
    when(reqCtx.getData(RequestContextSlot.IAST)).thenReturn(initialCtx);
    when(tracer.currentContext()).thenReturn(Context.root());

    // when
    IastContext resolved = provider.resolve();

    // then
    verify(tracer).currentContext();
    assertNull(resolved);

    // when
    clearInvocations(tracer, span);
    when(tracer.currentContext()).thenReturn(span);
    when(span.getRequestContext()).thenReturn(null);
    resolved = provider.resolve();

    // then
    verify(tracer).currentContext();
    verify(span).getRequestContext();
    assertNull(resolved);

    // when
    clearInvocations(tracer, span);
    when(span.getRequestContext()).thenReturn(reqCtx);
    resolved = provider.resolve();

    // then
    verify(tracer).currentContext();
    verify(span).getRequestContext();
    assertSame(initialCtx, resolved);
  }

  @Test
  void providerUsesAPoolOfTaintedObjects() {
    // when
    IastContext ctx = provider.buildRequestContext();
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    taintedObjects.taint(UUID.randomUUID(), new Range[0]);

    // then
    assertEquals(1, taintedObjects.count());
    assertEquals(0, provider.pool.size());

    // when
    provider.releaseRequestContext(ctx);

    // then
    assertEquals(0, taintedObjects.count());
    assertEquals(1, provider.pool.size());

    // when
    int maxPoolSize = Config.get().getIastMaxConcurrentRequests();
    List<IastContext> contexts = new ArrayList<>();
    for (int index = 0; index < 2 * maxPoolSize; index++) {
      contexts.add(provider.buildRequestContext());
    }

    // then
    assertEquals(0, provider.pool.size());

    // when
    contexts.forEach(provider::releaseRequestContext);

    // then
    assertEquals(maxPoolSize, provider.pool.size());
  }

  @Test
  void ensureThatTheContextReleasesAllTaintedObjectsOnClose() throws IOException {
    // setup
    IastRequestContext ctx = (IastRequestContext) provider.buildRequestContext();

    // when
    try (IastRequestContext closeable = ctx) {
      closeable.getTaintedObjects().taint(UUID.randomUUID(), new Range[0]);
    }

    // then
    assertEquals(0, ctx.getTaintedObjects().count());

    // when
    try (IastRequestContext closeable = ctx) {
      closeable.getTaintedObjects().taint(UUID.randomUUID(), new Range[0]);
      assertEquals(0, closeable.getTaintedObjects().count());
    }

    // then
    assertEquals(0, ctx.getTaintedObjects().count());
  }

  @Test
  void onReleaseContextOverheadContextResetIsCalled() {
    // setup
    OverheadContext overheadCtx = mock(OverheadContext.class);
    IastRequestContext ctx =
        new IastRequestContext(
            TaintedObjects.build(TaintedMap.build(TaintedMap.DEFAULT_CAPACITY)), overheadCtx);

    // when
    provider.releaseRequestContext(ctx);

    // then
    verify(overheadCtx).resetMaps();
  }
}
