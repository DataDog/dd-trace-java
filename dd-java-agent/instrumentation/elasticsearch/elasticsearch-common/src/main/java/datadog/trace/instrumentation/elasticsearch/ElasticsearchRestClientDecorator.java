package datadog.trace.instrumentation.elasticsearch;

import java.io.IOException;
import java.io.InputStream;
import org.apache.http.HttpEntity;
import org.elasticsearch.client.Response;

public class ElasticsearchRestClientDecorator
    extends BaseElasticsearchRestClientDecorator<HttpEntity, Response> {

  public static final ElasticsearchRestClientDecorator DECORATE =
      new ElasticsearchRestClientDecorator();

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
