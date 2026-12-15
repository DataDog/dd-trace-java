package datadog.trace.instrumentation.micronaut;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentSpan;
import static datadog.trace.instrumentation.micronaut.MicronautDecorator.DECORATE;
import static datadog.trace.instrumentation.micronaut.MicronautDecorator.PARENT_SPAN_ATTRIBUTE;
import static datadog.trace.instrumentation.micronaut.MicronautDecorator.SPAN_ATTRIBUTE;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.micronaut.http.HttpRequest;
import net.bytebuddy.asm.Advice;

public class ChannelRead0Advice {
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextScope beginRequest(@Advice.Argument(1) final HttpRequest<?> request) {
    final AgentSpan nettySpan = currentSpan();
    if (null == nettySpan) {
      // Micronaut-netty uses Netty so there needs to be a Netty span
      return null;
    }
    final AgentSpan span = startSpan("micronaut-controller", DECORATE.spanName()).setMeasured(true);
    DECORATE.afterStart(span);
    request.setAttribute(SPAN_ATTRIBUTE, span);
    request.setAttribute(PARENT_SPAN_ATTRIBUTE, nettySpan);

    return span.attachWithContext();
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void endRequest(@Advice.Enter final ContextScope scope) {
    if (scope != null) {
      scope.close();
    }
  }
}
