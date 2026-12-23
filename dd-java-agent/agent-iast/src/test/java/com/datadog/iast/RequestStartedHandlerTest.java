package com.datadog.iast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.overhead.OverheadController;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.iast.IastContext;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.stacktrace.StackWalker;
import org.junit.jupiter.api.Test;

class RequestStartedHandlerTest extends DDJavaSpecification {

  @Test
  void requestStartsSuccessfully() {
    // given
    OverheadController overheadController = mock(OverheadController.class);
    StackWalker stackWalker = mock(StackWalker.class);
    IastContext.Provider provider = mock(IastContext.Provider.class);
    Dependencies dependencies =
        new Dependencies(Config.get(), new Reporter(), overheadController, stackWalker, provider);
    RequestStartedHandler handler = new RequestStartedHandler(dependencies);
    IastRequestContext requestContext = mock(IastRequestContext.class);
    when(overheadController.acquireRequest()).thenReturn(true);
    when(provider.buildRequestContext()).thenReturn(requestContext);

    // when
    Flow<Object> flow = handler.get();

    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertSame(requestContext, flow.getResult());
    verify(overheadController).acquireRequest();
    verify(provider).buildRequestContext();
    verifyNoMoreInteractions(overheadController, stackWalker, provider, requestContext);
  }

  @Test
  void requestStartCannotAcquire() {
    // given
    OverheadController overheadController = mock(OverheadController.class);
    StackWalker stackWalker = mock(StackWalker.class);
    IastContext.Provider provider = mock(IastContext.Provider.class);
    Dependencies dependencies =
        new Dependencies(Config.get(), new Reporter(), overheadController, stackWalker, provider);
    RequestStartedHandler handler = new RequestStartedHandler(dependencies);
    when(overheadController.acquireRequest()).thenReturn(false);

    // when
    Flow<Object> flow = handler.get();

    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    assertNull(flow.getResult());
    verify(overheadController).acquireRequest();
    verifyNoMoreInteractions(overheadController, stackWalker, provider);
  }
}
