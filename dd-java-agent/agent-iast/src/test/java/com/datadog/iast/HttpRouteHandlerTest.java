package com.datadog.iast;

import static datadog.trace.api.gateway.RequestContextSlot.IAST;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import datadog.trace.api.gateway.RequestContext;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;

class HttpRouteHandlerTest extends DDJavaSpecification {

  @Test
  void routeIsSet() {
    // given
    HttpRouteHandler handler = new HttpRouteHandler();
    IastRequestContext iastCtx = mock(IastRequestContext.class);
    RequestContext ctx = mock(RequestContext.class);
    when(ctx.getData(IAST)).thenReturn(iastCtx);

    // when
    handler.accept(ctx, "/foo");

    // then
    verify(ctx).getData(IAST);
    verify(iastCtx).setRoute("/foo");
    verifyNoMoreInteractions(ctx, iastCtx);
  }

  @Test
  void doesNothingWhenContextMissing() {
    // given
    HttpRouteHandler handler = new HttpRouteHandler();
    RequestContext ctx = mock(RequestContext.class);
    when(ctx.getData(IAST)).thenReturn(null);

    // when
    handler.accept(ctx, "/foo");

    // then
    verify(ctx).getData(IAST);
    verifyNoMoreInteractions(ctx);
  }
}
