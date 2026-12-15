package datadog.trace.instrumentation.aws.v0;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.instrumentation.aws.v0.OnErrorDecorator.CONTEXT_CONTEXT_KEY;
import static datadog.trace.instrumentation.aws.v0.OnErrorDecorator.DECORATE;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;

import com.amazonaws.AmazonClientException;
import com.amazonaws.Request;
import com.amazonaws.handlers.RequestHandler2;
import datadog.context.Context;
import datadog.context.ContextHandle;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import net.bytebuddy.asm.Advice;

/**
 * This is additional 'helper' to catch cases when HTTP request throws exception different from
 * {@link AmazonClientException} (for example an error thrown by another handler). In these cases
 * {@link RequestHandler2#afterError} is not called.
 */
public class AWSHttpClientInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  private final String namespace;

  public AWSHttpClientInstrumentation(String namespace) {
    this.namespace = namespace;
  }

  @Override
  public String instrumentedType() {
    return namespace + ".http.AmazonHttpClient";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("doExecute")),
        AWSHttpClientInstrumentation.class.getName() + "$HttpClientAdvice");
  }

  public static class HttpClientAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextHandle methodEnter() {
      return InstrumenterConfig.get().isLegacyContextManagerEnabled()
          ? null
          : currentContext().checkpoint();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void methodExit(
        @Advice.Enter final ContextHandle previousContext,
        @Advice.Argument(value = 0, optional = true) final Request<?> request,
        @Advice.Thrown final Throwable throwable) {

      if (InstrumenterConfig.get().isLegacyContextManagerEnabled()) {
        final AgentSpan activeSpan = currentSpan();
        // check name in case TracingRequestHandler failed to activate the span
        if (activeSpan != null
            && (AwsNameCache.spanName(request).equals(activeSpan.getSpanName())
                || !activeSpan.isValid())) {
          AgentTracer.get().closeActive();
        }
      } else if (previousContext != null) {
        previousContext.swap();
      }

      if (throwable != null && request != null) {
        final Context context = request.getHandlerContext(CONTEXT_CONTEXT_KEY);
        if (context != null) {
          request.addHandlerContext(CONTEXT_CONTEXT_KEY, null);
          final AgentSpan span = spanFromContext(context);
          if (span != null) {
            DECORATE.onError(span, throwable);
            DECORATE.beforeFinish(span);
            span.finish();
          }
        }
      }
    }
  }
}
