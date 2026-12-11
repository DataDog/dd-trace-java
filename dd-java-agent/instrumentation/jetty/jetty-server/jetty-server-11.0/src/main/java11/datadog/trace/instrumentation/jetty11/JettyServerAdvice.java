package datadog.trace.instrumentation.jetty11;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.bootstrap.instrumentation.api.AgentSpan.fromContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator.DD_CONTEXT_ATTRIBUTE;
import static datadog.trace.instrumentation.jetty11.JettyDecorator.DD_PARENT_CONTEXT_ATTRIBUTE;
import static datadog.trace.instrumentation.jetty11.JettyDecorator.DECORATE;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.jetty.JettyRequestCompletion;
import net.bytebuddy.asm.Advice;
import org.eclipse.jetty.server.HttpChannel;
import org.eclipse.jetty.server.Request;

public class JettyServerAdvice {
  @AppliesOn(CONTEXT_TRACKING)
  public static class ContextTrackingAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.This final HttpChannel channel,
        @Advice.Local("parentScope") ContextScope parentScope
    ) {
      Request req = channel.getRequest();
      if (req.getAttribute(DD_CONTEXT_ATTRIBUTE) instanceof Context) {
        // re-entry: HandleAdvice will attach existing context
        return;
      }
      Context parentContext = DECORATE.extract(req);
      req.setAttribute(DD_PARENT_CONTEXT_ATTRIBUTE, parentContext);
      parentScope = parentContext.attach();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void closeScope(@Advice.Local("parentScope") ContextScope parentScope) {
      if (parentScope != null) {
        parentScope.close();
      }
    }
  }

  public static class HandleAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(
        @Advice.This final HttpChannel channel,
        @Advice.Local("agentSpan") AgentSpan span
    ) {
      Request req = channel.getRequest();

      Object existingContext = req.getAttribute(DD_CONTEXT_ATTRIBUTE);
      if (existingContext instanceof Context) {
        return ((Context) existingContext).attach();
      }

      final Object parentContextObj = req.getAttribute(DD_PARENT_CONTEXT_ATTRIBUTE);
      final Context parentContext =
          (parentContextObj instanceof Context) ? (Context) parentContextObj : rootContext();
      final Context context = DECORATE.startSpan(req, parentContext);
      final ContextScope scope = context.attach();
      span = fromContext(context);
      span.setMeasured(true);
      DECORATE.afterStart(span);
      DECORATE.onRequest(span, req, req, parentContext);

      req.setAttribute(DD_CONTEXT_ATTRIBUTE, context);
      req.setAttribute(CorrelationIdentifier.getTraceIdKey(), CorrelationIdentifier.getTraceId());
      req.setAttribute(CorrelationIdentifier.getSpanIdKey(), CorrelationIdentifier.getSpanId());
      return scope;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void closeScope(@Advice.Enter final ContextScope scope) {
      scope.close();
    }

    private void muzzleCheck(Request r) {
      // there must be a getAsyncContext returning a jakarta AsyncContext
      r.getAsyncContext();
    }
  }

  /**
   * Finishes the server span when Jetty resets the channel after sending the response.
   */
  public static class ResetAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void stopSpan(@Advice.This final HttpChannel channel) {
      DECORATE.finishSpan(channel, null);
    }

    private void muzzleCheck(HttpChannel connection) {
      connection.run();
    }
  }

  public static class CompletionFailureAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.This HttpChannel channel, @Advice.Thrown Throwable failure) {
      if (failure != null) {
        JettyRequestCompletion.recordFailure(channel.getRequest(), failure);
      }
    }
  }

  public static class AbortAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.This HttpChannel channel,
        @Advice.Argument(0) Throwable failure
    ) {
      if (failure != null) {
        DECORATE.finishSpan(channel, failure);
      }
    }
  }
}
