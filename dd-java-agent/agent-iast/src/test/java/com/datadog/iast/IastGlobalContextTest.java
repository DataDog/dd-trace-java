package com.datadog.iast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datadog.iast.model.Range;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.iast.IastContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class IastGlobalContextTest extends DDJavaSpecification {

  private static final AgentTracer.TracerAPI ORIGINAL_TRACER = AgentTracer.get();

  private RequestContext reqCtx;

  private IastGlobalContext.Provider provider;

  @BeforeEach
  void setup() {
    reqCtx = mock(RequestContext.class);
    AgentSpan span = mock(AgentSpan.class);
    lenient().when(span.get(any())).thenCallRealMethod();
    when(span.getSpanId()).thenReturn(123456L);
    when(span.getRequestContext()).thenReturn(reqCtx);
    AgentTracer.TracerAPI tracer = mock(AgentTracer.TracerAPI.class);
    when(tracer.currentContext()).thenReturn(span);

    AgentTracer.forceRegister(tracer);
    provider = new IastGlobalContext.Provider();
  }

  @AfterEach
  void cleanup() {
    AgentTracer.forceRegister(ORIGINAL_TRACER);
  }

  @Test
  void providerScopesTheContextToARequestUsingTheGlobalTaintedMap() {
    // given
    IastContext iastReqCtx = provider.buildRequestContext();
    when(reqCtx.getData(RequestContextSlot.IAST)).thenReturn(iastReqCtx);

    // when
    IastContext resolvedCtx = provider.resolve();

    // then
    assertNotSame(iastReqCtx, resolvedCtx);
    assertSame(provider.globalContext, resolvedCtx);
    TaintedObjects requestTaintedObjects = iastReqCtx.getTaintedObjects();
    TaintedObjects resolvedTaintedObjects = resolvedCtx.getTaintedObjects();
    assertSame(requestTaintedObjects, resolvedTaintedObjects);
  }

  @Test
  void releaseDoesNothingToTheTaintedObjects() {
    // when
    IastContext ctx = provider.buildRequestContext();
    TaintedObjects taintedObjects = ctx.getTaintedObjects();
    taintedObjects.taint(UUID.randomUUID(), new Range[0]);

    // then
    assertEquals(1, taintedObjects.count());

    // when
    provider.releaseRequestContext(ctx);

    // then
    assertEquals(1, taintedObjects.count());
  }
}
