package datadog.trace.instrumentation.elasticsearch_rest5;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.elasticsearch_rest5.Rest5ClientDecorator.DECORATE;
import static datadog.trace.instrumentation.elasticsearch_rest5.Rest5ClientDecorator.ELASTICSEARCH_JAVA;
import static datadog.trace.instrumentation.elasticsearch_rest5.Rest5ClientDecorator.OPERATION_NAME;

import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.ResponseListener;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

/**
 * Starts a span around {@code Rest5Client.performRequest} and {@code performRequestAsync}. The sync
 * call finishes the span on exit; the async call hands it to a {@link Rest5ResponseListener}.
 */
public class Rest5ClientAdvice {

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextScope onEnter(
      @Advice.Argument(0) final Request request,
      @Advice.Argument(value = 1, readOnly = false, optional = true)
          ResponseListener responseListener) {
    final AgentSpan span = startSpan(ELASTICSEARCH_JAVA.toString(), OPERATION_NAME);
    DECORATE.afterStart(span);
    DECORATE.onRequest(
        span,
        request.getMethod(),
        request.getEndpoint(),
        request.getEntity(),
        request.getParameters());

    if (responseListener != null) {
      responseListener = new Rest5ResponseListener(responseListener, span);
    }

    return activateSpan(span);
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void onExit(
      @Advice.Enter final ContextScope scope,
      @Advice.Thrown final Throwable throwable,
      @Advice.Return(typing = Assigner.Typing.DYNAMIC) final Object result) {
    if (scope == null) {
      return;
    }
    final AgentSpan span = spanFromScope(scope);
    if (throwable != null) {
      DECORATE.onError(span, throwable);
      DECORATE.beforeFinish(span);
      scope.close();
      span.finish();
    } else if (result instanceof Response) {
      DECORATE.onResponse(span, (Response) result);
      DECORATE.beforeFinish(span);
      scope.close();
      span.finish();
    } else {
      scope.close();
    }
  }
}
