package datadog.trace.instrumentation.elasticsearch_rest5;

import co.elastic.clients.transport.rest5_client.low_level.Response;
import datadog.trace.instrumentation.elasticsearch.BaseElasticsearchRestClientDecorator;
import java.io.IOException;
import java.io.InputStream;
import org.apache.hc.core5.http.HttpEntity;

public class Rest5ClientDecorator
    extends BaseElasticsearchRestClientDecorator<HttpEntity, Response> {

  public static final Rest5ClientDecorator DECORATE = new Rest5ClientDecorator();

  @Override
  protected long contentLength(final HttpEntity entity) {
    return entity.getContentLength();
  }

  @Override
  protected InputStream content(final HttpEntity entity) throws IOException {
    return entity.getContent();
  }

  @Override
  protected String peerHostname(final Response response) {
    return response.getHost() != null ? response.getHost().getHostName() : null;
  }

  @Override
  protected int peerPort(final Response response) {
    return response.getHost().getPort();
  }
}
