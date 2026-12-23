package datadog.trace.instrumentation.servlet5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers.hasClassNamed;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.hasSuperType;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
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
import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.atomic.AtomicBoolean;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Creates the {@code servlet.request} span on WebLogic 15+, which has no server instrumentation, as
 * the javax {@code Servlet3Advice} does on older WebLogic. Limited to WebLogic so containers whose
 * server instrumentation is disabled or missing keep their current behavior.
 */
@AutoService(InstrumenterModule.class)
public class WebLogicServletInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {
  public WebLogicServletInstrumentation() {
    super("servlet", "servlet-5");
  }

  @Override
  public int order() {
    // Wrap JakartaServletInstrumentation so it sees, and enriches, the span created here.
    return -1;
  }

  /**
   * Skips the module's servlet-api muzzle checks, which would fail on the WebLogic class-loader
   * matcher: WebLogic has no public artifact to check against. Its references are the Jakarta
   * Servlet API ones that {@link JakartaServletInstrumentation} is checked for.
   */
  @Override
  public String muzzleDirective() {
    return "weblogic";
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    return hasClassNamed("weblogic.servlet.internal.WebAppServletContext");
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

  /** Instrument {@code FilterChain.doFilter} too, so the span covers the filters. */
  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(namedOneOf("doFilter", "service"))
            .and(isPublic())
            .and(takesArguments(2))
            .and(takesArgument(0, named("jakarta.servlet.ServletRequest")))
            .and(takesArgument(1, named("jakarta.servlet.ServletResponse"))),
        getClass().getName() + "$WebLogicServletAdvice");
  }

  public static class WebLogicServletAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class, skipOn = Advice.OnNonDefaultValue.class)
    public static boolean before(
        @Advice.Argument(0) final ServletRequest request,
        @Advice.Argument(1) final ServletResponse response,
        @Advice.Local("contextScope") ContextScope scope,
        @Advice.Local("reactivated") boolean reactivated) {
      if (!(request instanceof HttpServletRequest) || !(response instanceof HttpServletResponse)) {
        return false;
      }
      final Object contextAttr = request.getAttribute(DD_CONTEXT_ATTRIBUTE);
      if (contextAttr instanceof Context && spanFromContext((Context) contextAttr) != null) {
        // Created by an outer FilterChain or a parent request (forward/include/async dispatch).
        if (activeSpan() == null) {
          // Async redispatch on a thread without tracing context: reactivate it for the dispatch.
          // The span is still finished by FinishAsyncListener.
          scope = ((Context) contextAttr).attach();
          reactivated = true;
        }
        return false;
      }

      final HttpServletRequest httpServletRequest = (HttpServletRequest) request;
      final Context parentContext = DECORATE.extract(httpServletRequest);
      final Context context = DECORATE.startSpan(httpServletRequest, parentContext);
      scope = context.attach();

      final AgentSpan span = spanFromContext(context);
      DECORATE.afterStart(span);
      final RequestContext requestContext = span.getRequestContext();
      if (requestContext != null) {
        // Lets AppSec block on decisions made after request entry, e.g. inside the application.
        requestContext.setBlockResponseFunction(
            new JakartaServletBlockResponseFunction(
                httpServletRequest, (HttpServletResponse) response));
      }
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
        @Advice.Local("contextScope") final ContextScope scope,
        @Advice.Local("reactivated") final boolean reactivated,
        @Advice.Thrown final Throwable throwable) {
      if (scope == null) {
        return;
      }
      if (reactivated) {
        scope.close();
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
