package datadog.trace.instrumentation.websocket.jsr256;

import static datadog.trace.bootstrap.instrumentation.decorator.WebsocketDecorator.DECORATE;
import static datadog.trace.bootstrap.instrumentation.websocket.HandlersExtractor.MESSAGE_TYPE_TEXT;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.NoopScope;
import datadog.trace.bootstrap.instrumentation.websocket.HandlerContext;
import java.io.IOException;
import java.io.Writer;

public class TracingWriter extends Writer {
  private final Writer delegate;
  private final HandlerContext.Sender handlerContext;

  public TracingWriter(Writer delegate, HandlerContext.Sender handlerContext) {
    super();
    this.delegate = delegate;
    this.handlerContext = handlerContext;
  }

  @Override
  public void write(char[] cbuf, int off, int len) throws IOException {
    final boolean doTrace = CallDepthThreadLocalMap.incrementCallDepth(HandlerContext.class) == 0;
    if (doTrace) {
      DECORATE.startOutboundFrameSpan(handlerContext, MESSAGE_TYPE_TEXT, len);
    }
    AgentSpan span = handlerContext.getWebsocketSpan();
    try (final ContextScope ignored =
        span != null ? span.attachWithContext() : NoopScope.INSTANCE) {
      delegate.write(cbuf, off, len);
    } finally {
      if (doTrace) {
        CallDepthThreadLocalMap.reset(HandlerContext.class);
      }
    }
  }

  @Override
  public void flush() throws IOException {
    delegate.flush();
  }

  @Override
  public void close() throws IOException {
    final boolean doTrace = CallDepthThreadLocalMap.incrementCallDepth(HandlerContext.class) == 0;
    AgentSpan span = handlerContext.getWebsocketSpan();
    try (final ContextScope ignored =
        span != null ? span.attachWithContext() : NoopScope.INSTANCE) {
      delegate.close();
    } finally {
      if (doTrace) {
        CallDepthThreadLocalMap.reset(HandlerContext.class);
        DECORATE.onFrameEnd(handlerContext);
      }
    }
  }
}
