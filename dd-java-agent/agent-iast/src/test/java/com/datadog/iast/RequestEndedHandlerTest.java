package com.datadog.iast;

import static com.datadog.iast.test.TaintedObjectsUtils.noOpTaintedObjects;
import static datadog.trace.api.gateway.RequestContextSlot.IAST;
import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import com.datadog.iast.overhead.OverheadController;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.IGSpanInfo;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.iast.IastContext;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.stacktrace.StackWalker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RequestEndedHandlerTest extends DDJavaSpecification {
  private static final String IAST_ENABLED_TAG = "_dd.iast.enabled";

  @BeforeEach
  void setup() {
    clearIastModules();
  }

  @Test
  void requestEndsWithIastContext() {
    // given
    OverheadController overheadController = mock(OverheadController.class);
    IastRequestContext iastCtx = new IastRequestContext(noOpTaintedObjects());
    StackWalker stackWalker = mock(StackWalker.class);
    IastContext.Provider provider = mock(IastContext.Provider.class);
    Dependencies dependencies =
        new Dependencies(Config.get(), new Reporter(), overheadController, stackWalker, provider);
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    TraceSegment traceSegment = mock(TraceSegment.class);
    RequestContext reqCtx = mock(RequestContext.class);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    when(reqCtx.getData(IAST)).thenReturn(iastCtx);
    IGSpanInfo spanInfo = mock(IGSpanInfo.class);
    // when
    Flow<Void> flow = handler.apply(reqCtx, spanInfo);
    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(reqCtx).getData(IAST);
    verify(reqCtx).getTraceSegment();
    verify(traceSegment).setTagTop(IAST_ENABLED_TAG, 1);
    verify(provider).releaseRequestContext(iastCtx);
    verify(overheadController).releaseRequest();
    verifyNoMoreInteractions(
        overheadController,
        stackWalker,
        provider,
        traceSegment,
        reqCtx,
        spanInfo
    );
  }

  @Test
  void requestEndsWithoutIastContext() {
    // given
    OverheadController overheadController = mock(OverheadController.class);
    StackWalker stackWalker = mock(StackWalker.class);
    IastContext.Provider provider = mock(IastContext.Provider.class);
    Dependencies dependencies =
        new Dependencies(Config.get(), new Reporter(), overheadController, stackWalker, provider);
    RequestEndedHandler handler = new RequestEndedHandler(dependencies);
    TraceSegment traceSegment = mock(TraceSegment.class);
    RequestContext reqCtx = mock(RequestContext.class);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    when(reqCtx.getData(IAST)).thenReturn(null);
    IGSpanInfo spanInfo = mock(IGSpanInfo.class);
    // when
    Flow<Void> flow = handler.apply(reqCtx, spanInfo);
    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(reqCtx).getData(IAST);
    verify(reqCtx).getTraceSegment();
    verify(traceSegment).setTagTop(IAST_ENABLED_TAG, 0);
    verifyNoMoreInteractions(
        overheadController,
        stackWalker,
        provider,
        traceSegment,
        reqCtx,
        spanInfo
    );
  }
}
