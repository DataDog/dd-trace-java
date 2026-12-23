package datadog.trace.instrumentation.tomcat;

import static datadog.trace.api.KnownTags.SERVLET_CONTEXT;
import static datadog.trace.api.KnownTags.SERVLET_PATH;
import static datadog.trace.api.KnownTags.USER_PRINCIPAL;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_REQUEST_HEADERS_X_DATADOG_ENDPOINT_SCAN;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_REQUEST_HEADERS_X_DATADOG_SECURITY_TEST;

import datadog.appsec.api.blocking.BlockingContentType;
import datadog.context.Context;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.URIDataAdapter;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator;
import java.io.IOException;
import java.util.Map;
import org.apache.catalina.connector.ClientAbortException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.tomcat.util.http.MimeHeaders;

public class TomcatDecorator
    extends HttpServerDecorator<Request, Request, Response, org.apache.coyote.Request> {
  public static final CharSequence TOMCAT_SERVER = UTF8BytesString.create("tomcat-server");

  public static final TomcatDecorator DECORATE = new TomcatDecorator();
  public static final String DD_PARENT_CONTEXT_ATTRIBUTE = "datadog.parent-context";
  public static final String DD_CONTEXT_PATH_ATTRIBUTE = "datadog.context.path";
  public static final String DD_SERVLET_PATH_ATTRIBUTE = "datadog.servlet.path";
  public static final String DD_REAL_STATUS_CODE = "datadog.servlet.real_status_code";
  public static final CharSequence SERVLET_REQUEST =
      UTF8BytesString.create(DECORATE.operationName());

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"tomcat"};
  }

  @Override
  protected CharSequence component() {
    return TOMCAT_SERVER;
  }

  @Override
  protected AgentPropagation.ContextVisitor<org.apache.coyote.Request> getter() {
    return ExtractAdapter.Request.GETTER;
  }

  @Override
  protected void tagSecurityTestingHeaders(AgentSpan span, org.apache.coyote.Request request) {
    if (request == null) {
      return;
    }
    MimeHeaders headers = request.getMimeHeaders();
    if (headers == null) {
      return;
    }
    tagSecurityTestingHeader(
        span, headers, "x-datadog-endpoint-scan", HTTP_REQUEST_HEADERS_X_DATADOG_ENDPOINT_SCAN);
    tagSecurityTestingHeader(
        span, headers, "x-datadog-security-test", HTTP_REQUEST_HEADERS_X_DATADOG_SECURITY_TEST);
  }

  private static void tagSecurityTestingHeader(
      AgentSpan span, MimeHeaders headers, String name, String tag) {
    // Match names without decoding unrelated headers; retain the first non-null value.
    for (int i = headers.findHeader(name, 0); i >= 0; i = headers.findHeader(name, i + 1)) {
      String value = ExtractAdapter.messageBytesToString(headers.getValue(i));
      if (value != null) {
        span.setTag(tag, value);
        return;
      }
    }
  }

  @Override
  protected AgentPropagation.ContextVisitor<Response> responseGetter() {
    return ExtractAdapter.Response.GETTER;
  }

  @Override
  public CharSequence spanName() {
    return SERVLET_REQUEST;
  }

  @Override
  protected String method(final Request request) {
    return request.getMethod();
  }

  @Override
  protected URIDataAdapter url(final Request request) {
    return new RequestURIDataAdapter(request);
  }

  @Override
  protected String peerHostIP(final Request request) {
    return request.getRemoteAddr();
  }

  @Override
  protected int peerPort(final Request request) {
    return request.getRemotePort();
  }

  @Override
  protected String getRequestHeader(final Request request, String key) {
    return request.getHeader(key);
  }

  @Override
  protected int status(final Response response) {
    int status = response.getStatus();
    if (status == 500) {
      Integer savedStatus = (Integer) response.getRequest().getAttribute(DD_REAL_STATUS_CODE);
      if (savedStatus != null) {
        return savedStatus;
      }
    }
    return status;
  }

  /**
   * Saves the status of a committed response that Tomcat is about to replace with 500 because of an
   * {@link IOException}. As in {@code AbstractProcessor.setErrorState}, that is almost certainly a
   * client disconnect. Other failures keep the 500.
   */
  public static void saveSentStatus(final org.apache.coyote.Response response) {
    org.apache.coyote.Request request = response.getRequest();
    if (request == null || request.getAttribute(DD_REAL_STATUS_CODE) != null) {
      return;
    }
    if (errorException(request) instanceof IOException) {
      request.setAttribute(DD_REAL_STATUS_CODE, response.getStatus());
    }
  }

  /**
   * Keeps the 500 when a read or write listener of the application fails with its own {@link
   * IOException}. When the connection fails, Tomcat throws a {@link ClientAbortException} into the
   * listener. For a write it also records the exception before the listener ends, in case the
   * application replaces it.
   */
  public static void onListenerFailure(
      final org.apache.coyote.Request request, final Throwable thrown) {
    if (request != null
        && !(thrown instanceof ClientAbortException)
        && errorException(request) == null) {
      request.setAttribute(DD_REAL_STATUS_CODE, 500);
    }
  }

  private static Object errorException(final org.apache.coyote.Request request) {
    Object throwable = request.getAttribute("javax.servlet.error.exception");
    if (throwable == null) {
      // Servlet 5+ (Tomcat 10+)
      throwable = request.getAttribute("jakarta.servlet.error.exception");
    }
    return throwable;
  }

  @Override
  protected String requestedSessionId(final Request request) {
    return request.getRequestedSessionId();
  }

  @Override
  protected void doOnRequest(
      final AgentSpan span,
      final Request connection,
      final Request request,
      final Context parentContext) {
    if (request != null) {
      String contextPath = request.getContextPath();
      String servletPath = request.getServletPath();

      if (null == contextPath || contextPath.isEmpty()) {
        contextPath = "/";
      }
      span.setTag(SERVLET_CONTEXT, contextPath);
      if (null != servletPath && !servletPath.isEmpty()) {
        span.setTag(SERVLET_PATH, servletPath);
      }

      // Used by AsyncContextInstrumentation because the context path may be reset
      // by the time the async context is dispatched.
      request.setAttribute(DD_CONTEXT_PATH_ATTRIBUTE, contextPath);
      request.setAttribute(DD_SERVLET_PATH_ATTRIBUTE, servletPath);
    }
    super.doOnRequest(span, connection, request, parentContext);
  }

  @Override
  protected boolean isAppSecOnResponseSeparate() {
    return true;
  }

  @Override
  protected void doOnResponse(AgentSpan span, Response response) {
    Request req = response.getRequest();
    if (Config.get().isServletPrincipalEnabled() && req.getUserPrincipal() != null) {
      span.setTag(USER_PRINCIPAL, req.getUserPrincipal().getName());
    }
    Object throwable = req.getAttribute("javax.servlet.error.exception");
    if (throwable == null) {
      // Servlet 4+ (Tomcat 10+)
      throwable = req.getAttribute("jakarta.servlet.error.exception");
    }
    if (throwable instanceof Throwable) {
      onError(span, (Throwable) throwable);
    }
    super.doOnResponse(span, response);
  }

  @Override
  protected BlockResponseFunction createBlockResponseFunction(
      final Request request, Request connection) {
    return new TomcatBlockResponseFunction(request);
  }

  public static class TomcatBlockResponseFunction implements BlockResponseFunction {
    private final Request request;
    private volatile boolean blockingResponseInitiated;

    public TomcatBlockResponseFunction(Request request) {
      this.request = request;
    }

    @Override
    public boolean tryCommitBlockingResponse(
        TraceSegment segment,
        int statusCode,
        BlockingContentType bct,
        Map<String, String> extraHeaders,
        String securityResponseId) {
      // A single request can trigger multiple blocking evaluations (e.g. one per multipart
      // part / body-parsing pass). Once a block has already been committed successfully, the
      // response being committed on a later call is expected, not a failure - treat later
      // calls as already handled rather than re-evaluating and reporting a spurious
      // block_failure for a block that actually succeeded.
      if (blockingResponseInitiated) {
        return true;
      }
      boolean committed =
          TomcatBlockingHelper.commitBlockingResponse(
              segment,
              request,
              request.getResponse(),
              statusCode,
              bct,
              extraHeaders,
              securityResponseId);
      if (committed) {
        blockingResponseInitiated = true;
      }
      return committed;
    }
  }
}
