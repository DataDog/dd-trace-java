package datadog.trace.instrumentation.micronaut.v4_0;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.instrumentation.micronaut.v4_0.MicronautDecorator.DECORATE;
import static datadog.trace.instrumentation.micronaut.v4_0.MicronautDecorator.PARENT_SPAN_ATTRIBUTE;
import static datadog.trace.instrumentation.micronaut.v4_0.MicronautDecorator.SPAN_ATTRIBUTE;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.micronaut.http.server.netty.NettyHttpRequest;
import net.bytebuddy.asm.Advice;

public class ChannelAcceptAdvice {
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextScope beginRequest(
      @Advice.FieldValue("nettyRequest") final NettyHttpRequest request) {
    final Context parentContext = currentContext();
    final AgentSpan nettySpan = spanFromContext(parentContext);

    if (request == null || nettySpan == null) {
      return null;
    }
    final AgentSpan span = startSpan("micronaut-controller", DECORATE.spanName()).setMeasured(true);
    DECORATE.afterStart(span);
    request.setAttribute(SPAN_ATTRIBUTE, span);
    request.setAttribute(PARENT_SPAN_ATTRIBUTE, nettySpan);

    return parentContext.with(span).attach();
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void endRequest(@Advice.Enter final ContextScope scope) {
    if (scope != null) {
      scope.close();
    }
  }
}
