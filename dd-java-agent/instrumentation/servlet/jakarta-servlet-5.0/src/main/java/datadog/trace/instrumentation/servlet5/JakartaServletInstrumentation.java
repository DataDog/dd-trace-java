package datadog.trace.instrumentation.servlet5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.hasSuperType;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.api.KnownTags.USER_PRINCIPAL;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator.DD_CONTEXT_ATTRIBUTE;
import static datadog.trace.instrumentation.servlet5.Servlet5Decorator.DECORATE;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.ClassloaderConfigurationOverrides;
import datadog.trace.api.Config;
import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.api.gateway.Flow;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.Principal;
import java.util.concurrent.atomic.AtomicBoolean;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class JakartaServletInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {
  public JakartaServletInstrumentation() {
    super("servlet", "servlet-5");
  }

  @Override
  public String hierarchyMarkerType() {
    return "jakarta.servlet.http.HttpServlet";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return hasSuperType(named(hierarchyMarkerType()))
        .or(implementsInterface(named("jakarta.servlet.FilterChain")));
  }

  /**
   * Instrument {@code FilterChain.doFilter} as well as {@code HttpServlet.service}, like the javax
   * {@code Servlet3Instrumentation}, so a fallback span covers the filters too.
   */
  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(namedOneOf("doFilter", "service"))
            .and(isPublic())
            .and(takesArguments(2))
            .and(takesArgument(0, named("jakarta.servlet.ServletRequest")))
            .and(takesArgument(1, named("jakarta.servlet.ServletResponse"))),
        getClass().getName() + "$JakartaServletAdvice");
  }

  public static class JakartaServletAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class, skipOn = Advice.OnNonDefaultValue.class)
    public static boolean before(
        @Advice.Argument(0) final ServletRequest request,
        @Advice.Argument(1) final ServletResponse response,
        @Advice.Local("resetCallDepth") boolean resetCallDepth,
        @Advice.Local("contextScope") ContextScope scope) {
      if (!(request instanceof HttpServletRequest) || !(response instanceof HttpServletResponse)) {
        return false;
      }

      final Object contextAttr = request.getAttribute(DD_CONTEXT_ATTRIBUTE);
      if (contextAttr instanceof Context) {
        final AgentSpan span = spanFromContext((Context) contextAttr);
        if (span != null) {
          // Tracing is already applied by a server instrumentation, an outer FilterChain or a
          // parent request (forward/include/async dispatch).
          if (CallDepthThreadLocalMap.incrementCallDepth(HttpServletRequest.class) == 0) {
            ClassloaderConfigurationOverrides.maybeEnrichSpan(span);
            resetCallDepth = true;
          }
          return false;
        }
      }

      // No server instrumentation created a span (e.g. WebLogic 15): create it here.
      final HttpServletRequest httpServletRequest = (HttpServletRequest) request;
      final Context parentContext = DECORATE.extract(httpServletRequest);
      final Context context = DECORATE.startSpan(httpServletRequest, parentContext);
      scope = context.attach();

      final AgentSpan span = spanFromContext(context);
      DECORATE.afterStart(span);
      DECORATE.onRequest(span, httpServletRequest, httpServletRequest, parentContext);

      httpServletRequest.setAttribute(DD_CONTEXT_ATTRIBUTE, context);
      httpServletRequest.setAttribute(
          CorrelationIdentifier.getTraceIdKey(), CorrelationIdentifier.getTraceId());
      httpServletRequest.setAttribute(
          CorrelationIdentifier.getSpanIdKey(), CorrelationIdentifier.getSpanId());

      final Flow.Action.RequestBlockingAction rba = span.getRequestBlockingAction();
      if (rba != null) {
        JakartaServletBlockingHelper.commitBlockingResponse(
            span.getRequestContext().getTraceSegment(),
            httpServletRequest,
            (HttpServletResponse) response,
            rba);
        span.getRequestContext().getTraceSegment().effectivelyBlocked();
        return true; // skip method body
      }
      return false;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void after(
        @Advice.Argument(0) final ServletRequest request,
        @Advice.Argument(1) final ServletResponse response,
        @Advice.Local("resetCallDepth") final boolean resetCallDepth,
        @Advice.Local("contextScope") final ContextScope scope,
        @Advice.Thrown final Throwable throwable) {
      // Set user.principal at every level, not only the outermost one: a filter may pass a
      // request wrapper that provides the principal down the chain.
      if (Config.get().isServletPrincipalEnabled() && request instanceof HttpServletRequest) {
        final Object contextAttr = request.getAttribute(DD_CONTEXT_ATTRIBUTE);
        if (contextAttr instanceof Context) {
          final AgentSpan span = spanFromContext((Context) contextAttr);
          final Principal principal = ((HttpServletRequest) request).getUserPrincipal();
          if (span != null && principal != null) {
            span.setTag(USER_PRINCIPAL, principal.getName());
          }
        }
      }
      if (resetCallDepth) {
        CallDepthThreadLocalMap.reset(HttpServletRequest.class);
        return;
      }
      if (scope == null) {
        return;
      }

      // This advice created the span, so it must also finish it. The casts are safe here.
      final AgentSpan span = spanFromContext(scope.context());
      final HttpServletResponse httpServletResponse = (HttpServletResponse) response;
      boolean finishSpan = false;
      if (request.isAsyncStarted()) {
        final AtomicBoolean activated = new AtomicBoolean();
        try {
          request
              .getAsyncContext()
              .addListener(new FinishAsyncListener(scope.context(), activated));
        } catch (final IllegalStateException ignored) {
          // the async request may have completed after the check above
        }
        if (!request.isAsyncStarted() && activated.compareAndSet(false, true)) {
          DECORATE.onResponse(span, httpServletResponse);
          finishSpan = true;
        }
      } else {
        DECORATE.onResponse(span, httpServletResponse);
        if (throwable != null) {
          if (httpServletResponse.getStatus() == HttpServletResponse.SC_OK) {
            // exception is thrown in filter chain, but status code is likely incorrect
            span.setHttpStatusCode(500);
          }
          DECORATE.onError(span, throwable);
        }
        finishSpan = true;
      }
      if (finishSpan) {
        DECORATE.beforeFinish(scope.context());
      }
      scope.close();
      if (finishSpan) {
        span.finish();
      }
    }
  }
}
