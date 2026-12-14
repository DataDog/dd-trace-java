package datadog.trace.instrumentation.vertx_5_0.client;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpClientDecorator;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import java.net.URI;
import java.net.URISyntaxException;

public final class VertxHttp2ClientDecorator
    extends HttpClientDecorator<HttpClientRequest, HttpClientResponse> {
  private static final CharSequence COMPONENT = UTF8BytesString.create("netty-client");
  public static final VertxHttp2ClientDecorator DECORATE = new VertxHttp2ClientDecorator();
  public static final CharSequence OPERATION_NAME =
      UTF8BytesString.create(DECORATE.operationName());

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"vertx"};
  }

  @Override
  protected CharSequence component() {
    return COMPONENT;
  }

  @Override
  protected void doAfterStart(AgentSpan span) {
    super.doAfterStart(span);
    if (OTEL_SEMANTICS) {
      span.setTag("network.protocol.version", "2");
    }
  }

  @Override
  protected String method(HttpClientRequest request) {
    return request.getMethod().name();
  }

  @Override
  protected URI url(HttpClientRequest request) {
    String url = request.absoluteURI();
    if (request.getMethod() == HttpMethod.CONNECT) {
      // Vert.x appends getURI() to absoluteURI(), but sends only :authority for CONNECT.
      url = url.substring(0, url.length() - request.getURI().length());
    }
    try {
      return new URI(url);
    } catch (URISyntaxException ignored) {
      return null;
    }
  }

  @Override
  protected int status(HttpClientResponse response) {
    return response.statusCode();
  }

  @Override
  protected String getRequestHeader(HttpClientRequest request, String name) {
    return request.headers().get(name);
  }

  @Override
  protected String getResponseHeader(HttpClientResponse response, String name) {
    return response.getHeader(name);
  }
}
