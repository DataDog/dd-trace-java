package com.datadog.iast;

import static datadog.trace.api.gateway.RequestContextSlot.IAST;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import datadog.trace.api.gateway.RequestContext;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;

class RequestHeaderHandlerTest extends DDJavaSpecification {

  @Test
  void forwardedProtoIsSet() {
    // given
    RequestHeaderHandler handler = new RequestHeaderHandler();
    IastRequestContext iastCtx = mock(IastRequestContext.class);
    RequestContext ctx = mock(RequestContext.class);
    when(ctx.getData(IAST)).thenReturn(iastCtx);

    // when
    handler.accept(ctx, "X-Forwarded-Proto", "https");

    // then
    verify(ctx).getData(IAST);
    verify(iastCtx).setxForwardedProto("https");
    verifyNoMoreInteractions(ctx, iastCtx);
  }

  @Test
  void forwardedProtoIsNotSet() {
    // given
    RequestHeaderHandler handler = new RequestHeaderHandler();
    IastRequestContext iastCtx = mock(IastRequestContext.class);
    RequestContext ctx = mock(RequestContext.class);
    when(ctx.getData(IAST)).thenReturn(iastCtx);

    // when
    handler.accept(ctx, "Custom-Header", "https");

    // then
    verify(ctx).getData(IAST);
    verifyNoMoreInteractions(ctx, iastCtx);
  }
}
