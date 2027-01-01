package datadog.trace.instrumentation.weblogic;

import static datadog.trace.api.KnownTags.SERVLET_CONTEXT;
import static datadog.trace.api.KnownTags.SERVLET_PATH;

import datadog.context.Context;
import datadog.trace.api.ClassloaderConfigurationOverrides;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.URIDataAdapter;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator;
import datadog.trace.instrumentation.servlet5.HttpServletExtractAdapter;
import datadog.trace.instrumentation.servlet5.ServletRequestURIAdapter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import javax.annotation.Nonnull;

/**
 * Decorates the {@code servlet.request} span that {@link WebLogicServletInstrumentation} creates on
 * WebLogic 15+. Jakarta twin of the javax {@code Servlet3Decorator}.
 */
public class WebLogicServletDecorator
    extends HttpServerDecorator<
        HttpServletRequest, HttpServletRequest, HttpServletResponse, HttpServletRequest> {
  private static final CharSequence JAVA_WEB_SERVLET = UTF8BytesString.create("java-web-servlet");

  public static final WebLogicServletDecorator DECORATE = new WebLogicServletDecorator();
  private static final CharSequence SERVLET_REQUEST =
      UTF8BytesString.create(DECORATE.operationName());

  @Override
  protected String[] instrumentationNames() {
    // "servlet-5" is left out: it would read DD_TRACE_SERVLET_5_ANALYTICS_*, which is not a
    // supported configuration. DD_TRACE_SERVLET_ANALYTICS_* still applies.
    return new String[] {"servlet"};
  }

  @Override
  protected CharSequence component() {
    return JAVA_WEB_SERVLET;
  }

  @Override
  protected AgentPropagation.ContextVisitor<HttpServletRequest> getter() {
    return HttpServletExtractAdapter.Request.GETTER;
  }

  @Override
  protected AgentPropagation.ContextVisitor<HttpServletResponse> responseGetter() {
    return HttpServletExtractAdapter.Response.GETTER;
  }

  @Override
  public CharSequence spanName() {
    return SERVLET_REQUEST;
  }

  @Override
  protected String method(final HttpServletRequest httpServletRequest) {
    return httpServletRequest.getMethod();
  }

  @Override
  protected URIDataAdapter url(final HttpServletRequest httpServletRequest) {
    return new ServletRequestURIAdapter(httpServletRequest);
  }

  @Override
  protected String peerHostIP(final HttpServletRequest httpServletRequest) {
    return httpServletRequest.getRemoteAddr();
  }

  @Override
  protected int peerPort(final HttpServletRequest httpServletRequest) {
    return httpServletRequest.getRemotePort();
  }

  @Override
  protected int status(final HttpServletResponse httpServletResponse) {
    return httpServletResponse.getStatus();
  }

  @Override
  protected String requestedSessionId(final HttpServletRequest request) {
    return request.getRequestedSessionId();
  }

  @Override
  protected String getRequestHeader(final HttpServletRequest request, String key) {
    return request.getHeader(key);
  }

  @Override
  protected void doOnRequest(
      final AgentSpan span,
      final HttpServletRequest connection,
      final HttpServletRequest request,
      final Context parentContext) {
    assert span != null;
    ClassloaderConfigurationOverrides.maybeEnrichSpan(span);
    span.setTag(SERVLET_CONTEXT, request.getContextPath());
    span.setTag(SERVLET_PATH, request.getServletPath());
    super.doOnRequest(span, connection, request, parentContext);
  }

  @Override
  protected void doOnError(
      @Nonnull final AgentSpan span, @Nonnull final Throwable throwable, byte errorPriority) {
    if (throwable instanceof ServletException && throwable.getCause() != null) {
      super.doOnError(span, throwable.getCause(), errorPriority);
    } else {
      super.doOnError(span, throwable, errorPriority);
    }
  }
}
