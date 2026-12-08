package datadog.trace.instrumentation.jetty10;

import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.bootstrap.instrumentation.api.URIDataAdapter;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator;
import datadog.trace.instrumentation.jetty.JettyBlockResponseFunction;
import datadog.trace.instrumentation.jetty9.RequestURIDataAdapter;
import java.net.InetSocketAddress;
import org.eclipse.jetty.server.HttpChannel;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;

/**
 * Shared decorator for response blocking and dispatch spans on Jetty 10 and 11.
 *
 * <p>Jetty 10 uses {@code javax.servlet}, and Jetty 11 uses {@code jakarta.servlet}. Each version's
 * tracing decorator handles its servlet exceptions so this shared decorator passes Muzzle
 * validation on both versions.
 */
public class JettySharedDecorator extends HttpServerDecorator<Request, Request, Response, Request> {
  public static final CharSequence JETTY_SERVER = UTF8BytesString.create("jetty-server");
  public static final JettySharedDecorator DECORATE = new JettySharedDecorator();
  public static final CharSequence SERVLET_REQUEST =
      UTF8BytesString.create(DECORATE.operationName());

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"jetty"};
  }

  @Override
  protected CharSequence component() {
    return JETTY_SERVER;
  }

  @Override
  protected AgentPropagation.ContextVisitor<Request> getter() {
    return ExtractAdapter.Request.GETTER;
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
    // Avoid Request.getRemoteAddr() since ForwardedRequestCustomizer overrides it with
    // the value resolved from x-forwarded-for and similar proxy headers. Peer information
    // must be the actual socket peer.
    HttpChannel channel = request.getHttpChannel();
    if (channel != null) {
      InetSocketAddress remote = channel.getRemoteAddress();
      if (remote != null && remote.getAddress() != null) {
        return remote.getAddress().getHostAddress();
      }
    }
    return request.getRemoteAddr();
  }

  @Override
  protected int peerPort(final Request request) {
    HttpChannel channel = request.getHttpChannel();
    if (channel != null) {
      InetSocketAddress remote = channel.getRemoteAddress();
      if (remote != null) {
        return remote.getPort();
      }
    }
    return request.getRemotePort();
  }

  @Override
  protected int status(final Response response) {
    return response.getStatus();
  }

  @Override
  protected boolean isAppSecOnResponseSeparate() {
    return true;
  }

  @Override
  protected String getRequestHeader(final Request request, String key) {
    return request.getHeader(key);
  }

  @Override
  protected BlockResponseFunction createBlockResponseFunction(Request request, Request connection) {
    return new JettyBlockResponseFunction(request);
  }
}
