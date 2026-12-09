package datadog.trace.instrumentation.vertx_5_0.client;

import datadog.trace.bootstrap.instrumentation.api.URIUtils;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpClientDecorator;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import java.net.URI;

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
  protected String method(HttpClientRequest request) {
    return request.getMethod().name();
  }

  @Override
  protected URI url(HttpClientRequest request) {
    return URIUtils.safeParse(request.absoluteURI());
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
