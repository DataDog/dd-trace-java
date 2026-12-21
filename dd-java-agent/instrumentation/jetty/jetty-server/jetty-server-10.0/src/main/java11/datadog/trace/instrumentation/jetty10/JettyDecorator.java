package datadog.trace.instrumentation.jetty10;

import static datadog.trace.api.KnownTags.USER_PRINCIPAL;

import datadog.context.Context;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.jetty.JettyRequestCompletion;
import javax.servlet.ServletException;
import org.eclipse.jetty.server.HttpChannel;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;

/**
 * Decorates Jetty 10 servlet spans.
 *
 * <p>Span completion unwraps {@code javax.servlet.ServletException}. Keeping that dependency here
 * lets the shared {@link JettySharedDecorator} run on Jetty 11, which uses {@code jakarta.servlet}.
 */
public class JettyDecorator extends JettySharedDecorator {
  public static final JettyDecorator DECORATE = new JettyDecorator();
  public static final String DD_CONTEXT_PATH_ATTRIBUTE = "datadog.context.path";
  public static final String DD_SERVLET_PATH_ATTRIBUTE = "datadog.servlet.path";
  public static final String DD_PARENT_CONTEXT_ATTRIBUTE = "datadog.parent-context";

  public void finishSpan(HttpChannel channel, Throwable completionFailure) {
    Context context =
        JettyRequestCompletion.contextToFinish(channel.getRequest(), completionFailure);
    if (context == null) {
      return;
    }
    AgentSpan span = AgentSpan.fromContext(context);
    if (span != null) {
      onResponse(span, channel);
      span.finish();
    }
    beforeFinish(context);
  }

  private void onResponse(AgentSpan span, HttpChannel channel) {
    Request request = channel.getRequest();
    Response response = channel.getResponse();
    if (Config.get().isServletPrincipalEnabled() && request.getUserPrincipal() != null) {
      span.setTag(USER_PRINCIPAL, request.getUserPrincipal().getName());
    }
    Object ex = request.getAttribute("javax.servlet.error.exception");
    if (ex instanceof Throwable) {
      Throwable throwable = (Throwable) ex;
      if (throwable instanceof ServletException) {
        throwable = ((ServletException) throwable).getRootCause();
      }
      onError(span, throwable);
    }
    super.onResponse(span, response);
  }
}
