package datadog.trace.instrumentation.synapse3;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.instrumentation.synapse3.SynapseServerDecorator.DECORATE;
import static datadog.trace.instrumentation.synapse3.SynapseServerDecorator.SYNAPSE_CONTEXT_KEY;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import net.bytebuddy.asm.Advice;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.nio.ContentEncoder;
import org.apache.http.nio.NHttpServerConnection;

@AutoService(InstrumenterModule.class)
public final class SynapseServerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public SynapseServerInstrumentation() {
    super("synapse3-server", "synapse3");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.synapse.transport.passthru.SourceHandler";
  }

  @Override
  public void methodAdvice(final MethodTransformer transformer) {
    transformer.applyAdvices(
        isMethod()
            .and(named("requestReceived"))
            .and(takesArgument(0, named("org.apache.http.nio.NHttpServerConnection"))),
        getClass().getName() + "$ServerRequestContextTrackingAdvice",
        getClass().getName() + "$ServerRequestAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("responseReady"))
            .and(takesArgument(0, named("org.apache.http.nio.NHttpServerConnection"))),
        getClass().getName() + "$ServerResponseAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("outputReady"))
            .and(takesArgument(0, named("org.apache.http.nio.NHttpServerConnection")))
            .and(takesArgument(1, named("org.apache.http.nio.ContentEncoder"))),
        getClass().getName() + "$ServerResponseCompleteAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(namedOneOf("closed", "exception", "timeout"))
            .and(takesArgument(0, named("org.apache.http.nio.NHttpServerConnection"))),
        getClass().getName() + "$ServerErrorResponseAdvice");
  }

  @AppliesOn(CONTEXT_TRACKING)
  public static final class ServerRequestContextTrackingAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(@Advice.Argument(0) final NHttpServerConnection connection) {
      HttpRequest request = connection.getHttpRequest();
      Context parentContext = DECORATE.extract(request);
      return parentContext.attach();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Enter final ContextScope scope) {
      scope.close();
    }
  }

  public static final class ServerRequestAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope beginRequest(
        @Advice.Argument(0) final NHttpServerConnection connection) {

      // check incoming request for distributed trace ids
      HttpRequest request = connection.getHttpRequest();
      Context parentContext = currentContext(); // parent context attached by ContextTrackingAdvice
      Context context = DECORATE.startSpan(request, parentContext);
      ContextScope scope = context.attach();
      AgentSpan span = spanFromContext(context);
      DECORATE.afterStart(span);
      DECORATE.onRequest(span, connection, request, parentContext);

      // capture context (which contains span) to be finished by one of the various server response
      // advices
      connection.getContext().setAttribute(SYNAPSE_CONTEXT_KEY, context);

      return scope;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void requestReceived(@Advice.Enter final ContextScope scope) {
      scope.close();
    }
  }

  public static final class ServerResponseAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope beginResponse(
        @Advice.Argument(0) final NHttpServerConnection connection) {
      // don't remove stored context here because the response callback may run multiple times
      Context context = (Context) connection.getContext().getAttribute(SYNAPSE_CONTEXT_KEY);
      if (null != context) {
        return context.attach();
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void responseReady(
        @Advice.Argument(0) final NHttpServerConnection connection,
        @Advice.Enter final ContextScope scope,
        @Advice.Thrown final Throwable error) {
      if (null == scope) {
        return;
      }
      final AgentSpan span = spanFromContext(scope.context());
      final HttpResponse httpResponse = connection.getHttpResponse();
      boolean isFinal = false;
      if (httpResponse != null && httpResponse.getStatusLine() != null) {
        isFinal = httpResponse.getStatusLine().getStatusCode() >= 200;
      }

      if (isFinal) {
        DECORATE.onResponse(span, httpResponse);
      }
      if (null != error) {
        DECORATE.onError(span, error);
      }

      if ((isFinal || error != null)
          && connection.getContext().removeAttribute(SYNAPSE_CONTEXT_KEY) != null) {
        DECORATE.beforeFinish(scope.context());
        scope.close();
        span.finish();
      } else {
        scope.close();
      }
    }
  }

  /**
   * Finishes the span once the response has been written in full, unless another advice already
   * did. A GET request answered by the server worker, such as {@code ?wsdl}, submits its response
   * from the worker thread, so {@code responseReady} never sees it; if the I/O reactor writes the
   * whole response before the worker's {@code run()} exits, the connection has already dropped the
   * response and the worker can't finish the span either.
   */
  public static final class ServerResponseCompleteAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void responseComplete(
        @Advice.Argument(0) final NHttpServerConnection connection,
        @Advice.Argument(1) final ContentEncoder encoder) {
      if (!encoder.isCompleted()) {
        return;
      }
      // the connection still holds the response here: it resets its output after outputReady
      Context context = (Context) connection.getContext().removeAttribute(SYNAPSE_CONTEXT_KEY);
      if (null != context && context != rootContext()) {
        AgentSpan span = spanFromContext(context);
        if (null != span) {
          HttpResponse httpResponse = connection.getHttpResponse();
          if (null != httpResponse) {
            DECORATE.onResponse(span, httpResponse);
          }
          DECORATE.beforeFinish(context);
          span.finish();
        }
      }
    }
  }

  public static final class ServerErrorResponseAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void errorResponse(
        @Advice.Argument(0) final NHttpServerConnection connection,
        @Advice.Argument(value = 1, optional = true) final Object error) {
      // check and remove context so it won't be finished twice
      Context context = (Context) connection.getContext().removeAttribute(SYNAPSE_CONTEXT_KEY);
      if (null != context && context != rootContext()) {
        AgentSpan span = spanFromContext(context);
        if (null != span) {
          if (error instanceof Throwable) {
            DECORATE.onError(span, (Throwable) error);
          } else {
            span.setError(true);
          }
          DECORATE.beforeFinish(context);
          span.finish();
        }
      }
    }
  }
}
