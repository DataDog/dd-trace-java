package datadog.trace.instrumentation.elasticsearch;

import static datadog.trace.api.KnownTags.ELASTICSEARCH_BODY;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_PARAMS;
import static datadog.trace.api.KnownTags.HTTP_METHOD;
import static datadog.trace.api.KnownTags.HTTP_URL;
import static datadog.trace.api.KnownTags.PEER_HOSTNAME;
import static datadog.trace.bootstrap.instrumentation.decorator.http.HttpResourceDecorator.HTTP_RESOURCE_DECORATOR;

import datadog.trace.api.Config;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.DBTypeProcessingDatabaseClientDecorator;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Span semantics shared by the Elasticsearch low-level REST clients. Subclasses adapt the client's
 * request entity and response types, which differ between the Apache HttpClient 4 based {@code
 * RestClient} and the Apache HttpClient 5 based {@code Rest5Client}.
 *
 * @param <ENTITY> the request entity type
 * @param <RESPONSE> the response type
 */
public abstract class BaseElasticsearchRestClientDecorator<ENTITY, RESPONSE>
    extends DBTypeProcessingDatabaseClientDecorator {
  private static final int MAX_ELASTICSEARCH_BODY_CONTENT_LENGTH = 25000;

  private static final String SERVICE_NAME =
      SpanNaming.instance().namingSchema().database().service("elasticsearch");

  public static final CharSequence OPERATION_NAME =
      UTF8BytesString.create(
          SpanNaming.instance().namingSchema().database().operation("elasticsearch.rest"));
  public static final CharSequence ELASTICSEARCH_JAVA =
      UTF8BytesString.create("elasticsearch-java");

  /** Returns the length of the request entity, or a negative number if unknown. */
  protected abstract long contentLength(ENTITY entity);

  /** Returns a stream over the request entity's content. */
  protected abstract InputStream content(ENTITY entity) throws IOException;

  /** Returns the host name the response came from, or {@code null} if unknown. */
  protected abstract String peerHostname(RESPONSE response);

  /** Returns the port the response came from. */
  protected abstract int peerPort(RESPONSE response);

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"elasticsearch"};
  }

  @Override
  protected String service() {
    return SERVICE_NAME;
  }

  @Override
  protected CharSequence component() {
    return ELASTICSEARCH_JAVA;
  }

  @Override
  protected CharSequence spanType() {
    return InternalSpanTypes.ELASTICSEARCH;
  }

  @Override
  protected String dbType() {
    return "elasticsearch";
  }

  @Override
  protected String dbUser(final Object o) {
    return null;
  }

  @Override
  protected String dbInstance(final Object o) {
    return null;
  }

  @Override
  protected String dbHostname(Object o) {
    return null;
  }

  private String getElasticsearchRequestBody(ENTITY entity) {
    try (BufferedReader bodyBufferedReader =
        new BufferedReader(new InputStreamReader(content(entity), StandardCharsets.UTF_8))) {
      StringBuilder bodyStringBuilder = new StringBuilder();
      String bodyline;
      while ((bodyline = bodyBufferedReader.readLine()) != null) {
        bodyStringBuilder.append(bodyline);
      }
      return bodyStringBuilder.toString();
    } catch (IOException e) {
      return "";
    }
  }

  public void onRequest(
      final AgentSpan span,
      final String method,
      final String endpoint,
      final ENTITY entity,
      final Map<String, String> parameters) {
    span.setTag(HTTP_METHOD, method);
    span.setTag(HTTP_URL, endpoint);

    final Config config = Config.get();
    if (config.isElasticsearchBodyEnabled() || config.isElasticsearchBodyAndParamsEnabled()) {
      if (entity != null) {
        long contentLength = contentLength(entity);
        if (contentLength <= MAX_ELASTICSEARCH_BODY_CONTENT_LENGTH) {
          span.setTag(ELASTICSEARCH_BODY, getElasticsearchRequestBody(entity));
        } else {
          span.setTag(
              ELASTICSEARCH_BODY,
              "<body size "
                  + contentLength
                  + " exceeds limit of "
                  + MAX_ELASTICSEARCH_BODY_CONTENT_LENGTH
                  + ">");
        }
      }
    }

    if (config.isElasticsearchParamsEnabled() || config.isElasticsearchBodyAndParamsEnabled()) {
      if (parameters != null) {
        StringBuilder queryParametersStringBuilder = new StringBuilder();
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
          queryParametersStringBuilder.append(
              parameter.getKey() + "=" + parameter.getValue() + "&");
        }
        if (queryParametersStringBuilder.length() >= 1) {
          queryParametersStringBuilder.deleteCharAt(queryParametersStringBuilder.length() - 1);
        }
        span.setTag(ELASTICSEARCH_PARAMS, queryParametersStringBuilder.toString());
      }
    }
    HTTP_RESOURCE_DECORATOR.withClientPath(span, method, endpoint);
  }

  public void onResponse(final AgentSpan span, final RESPONSE response) {
    if (response != null) {
      String hostname = peerHostname(response);
      if (hostname != null) {
        span.setTag(PEER_HOSTNAME, hostname);
        setPeerPort(span, peerPort(response));
      }
    }
  }
}
