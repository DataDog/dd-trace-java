package datadog.trace.instrumentation.elasticsearch_rest5;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TagsMatcher.defaultTags;
import static datadog.trace.agent.test.assertions.TagsMatcher.error;
import static datadog.trace.agent.test.assertions.TagsMatcher.tag;
import static datadog.trace.agent.test.assertions.TraceMatcher.SORT_BY_START_TIME;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.test.junit.utils.assertions.Matchers.any;
import static datadog.trace.test.junit.utils.assertions.Matchers.is;
import static datadog.trace.test.junit.utils.assertions.Matchers.validates;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.testcontainers.containers.wait.strategy.Wait.forHttp;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.cluster.HealthResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.ResponseListener;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.assertions.SpanMatcher;
import datadog.trace.agent.test.assertions.TagsMatcher;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.DDTags;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.test.junit.utils.assertions.Matcher;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

class Rest5ClientTest extends AbstractInstrumentationTest {
  private static GenericContainer<?> elasticsearch;
  private static Rest5Client client;
  private static String host;
  private static int port;

  @BeforeAll
  static void startServer() {
    elasticsearch =
        new GenericContainer<>(
                DockerImageName.parse(System.getProperty("test.elasticsearch.image"))
                    .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withExposedPorts(9200)
            .withEnv("discovery.type", "single-node")
            .withEnv("xpack.security.enabled", "false")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
            .waitingFor(
                forHttp("/_cluster/health?wait_for_status=yellow")
                    .forPort(9200)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(3)));
    elasticsearch.start();
    host = elasticsearch.getHost();
    port = elasticsearch.getMappedPort(9200);
    client = Rest5Client.builder(new HttpHost("http", host, port)).build();
  }

  @AfterAll
  static void stopServer() throws Exception {
    if (client != null) {
      client.close();
    }
    if (elasticsearch != null) {
      elasticsearch.stop();
    }
  }

  @Test
  void syncRequest() throws Exception {
    Response response = client.performRequest(new Request("GET", "_cluster/health"));

    assertEquals(200, response.getStatusCode());
    assertTrue(EntityUtils.toString(response.getEntity()).contains("\"status\""));
    assertClientTrace("GET", "_cluster/health", 200);
  }

  @Test
  void asyncRequest() throws Exception {
    BlockingResponseListener listener = new BlockingResponseListener();
    client.performRequestAsync(new Request("GET", "_cluster/health"), listener);

    assertTrue(listener.latch.await(10, SECONDS));
    assertNull(listener.exception);
    assertNotNull(listener.response);
    assertEquals(200, listener.response.getStatusCode());
    assertClientTrace("GET", "_cluster/health", 200);
  }

  @Test
  void clientErrorResponseIsNotAnError() throws Exception {
    // Rest5Client returns 4xx responses instead of throwing; only 5xx raise ResponseException.
    Response response = client.performRequest(new Request("GET", "missing-index/_doc/1"));

    assertEquals(404, response.getStatusCode());
    assertClientTrace("GET", "missing-index/_doc/1", 404);
  }

  @Test
  void syncConnectionFailure() throws Exception {
    try (Rest5Client unreachable = unreachableClient()) {
      assertThrows(
          ConnectException.class,
          () -> unreachable.performRequest(new Request("GET", "_cluster/health")));
    }
    assertConnectionFailureTrace("GET", "_cluster/health");
  }

  @Test
  void asyncConnectionFailure() throws Exception {
    BlockingResponseListener listener = new BlockingResponseListener();
    try (Rest5Client unreachable = unreachableClient()) {
      unreachable.performRequestAsync(new Request("GET", "_cluster/health"), listener);
      assertTrue(listener.latch.await(10, SECONDS));
    }
    assertNull(listener.response);
    assertInstanceOf(ConnectException.class, listener.exception);
    assertConnectionFailureTrace("GET", "_cluster/health");
  }

  @Test
  void highLevelClientRequest() throws Exception {
    Rest5ClientTransport transport = new Rest5ClientTransport(client, new JacksonJsonpMapper());
    HealthResponse health = new ElasticsearchClient(transport).cluster().health();

    assertNotNull(health.status());
    assertClientTrace("GET", "/_cluster/health", 200);
  }

  private void assertClientTrace(String method, String endpoint, int status) {
    assertTraces(
        trace(
            SORT_BY_START_TIME,
            elasticsearchSpan(method, endpoint)
                .error(false)
                .tags(
                    concat(
                        elasticsearchTags(method, endpoint),
                        tag(Tags.PEER_HOSTNAME, text(host)),
                        tag(Tags.PEER_PORT, is(port)))),
            httpClientSpan(method, status).error(status >= 400)));
  }

  private void assertConnectionFailureTrace(String method, String endpoint) {
    assertTraces(
        trace(
            SORT_BY_START_TIME,
            elasticsearchSpan(method, endpoint)
                .error()
                .tags(
                    concat(
                        elasticsearchTags(method, endpoint),
                        error(ConnectException.class),
                        tag(DDTags.ERROR_MSG, any()))),
            span()
                .childOfPrevious()
                .operationName(Pattern.compile("http\\.request"))
                .type(DDSpanTypes.HTTP_CLIENT)
                .error()));
  }

  private static Rest5Client unreachableClient() throws IOException {
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    return Rest5Client.builder(new HttpHost("http", "localhost", closedPort)).build();
  }

  private static SpanMatcher elasticsearchSpan(String method, String endpoint) {
    return span()
        .root()
        .serviceName("elasticsearch")
        .operationName(Pattern.compile("elasticsearch\\.rest\\.query"))
        .resourceName(resource -> resource.toString().equals(method + " " + normalized(endpoint)))
        .type(DDSpanTypes.ELASTICSEARCH);
  }

  private static Matcher<Object> text(String expected) {
    return validates(value -> value != null && expected.equals(value.toString()));
  }

  /** Numeric path segments are normalized by the client resource decorator. */
  private static String normalized(String endpoint) {
    return endpoint.replaceAll("/\\d+(?=/|$)", "/?");
  }

  private static TagsMatcher[] elasticsearchTags(String method, String endpoint) {
    return new TagsMatcher[] {
      tag(Tags.COMPONENT, text("elasticsearch-java")),
      tag(Tags.SPAN_KIND, text(Tags.SPAN_KIND_CLIENT)),
      tag(Tags.HTTP_METHOD, text(method)),
      tag(Tags.HTTP_URL, text(endpoint)),
      tag(Tags.DB_TYPE, text("elasticsearch")),
      tag("_dd.svc_src", any()),
      defaultTags()
    };
  }

  private static TagsMatcher[] concat(TagsMatcher[] base, TagsMatcher... extra) {
    TagsMatcher[] all = Arrays.copyOf(base, base.length + extra.length);
    System.arraycopy(extra, 0, all, base.length, extra.length);
    return all;
  }

  private static SpanMatcher httpClientSpan(String method, int status) {
    return span()
        .childOfPrevious()
        .operationName(Pattern.compile("http\\.request"))
        .type(DDSpanTypes.HTTP_CLIENT)
        .tags(
            tag(Tags.COMPONENT, text("apache-httpclient5")),
            tag(Tags.HTTP_METHOD, text(method)),
            tag(Tags.HTTP_STATUS, is(status)),
            tag(Tags.PEER_HOSTNAME, text(host)),
            tag(Tags.PEER_PORT, is(port)),
            tag(Tags.HTTP_URL, any()),
            tag(Tags.SPAN_KIND, text(Tags.SPAN_KIND_CLIENT)),
            tag("_dd.svc_src", any()),
            defaultTags());
  }

  private static final class BlockingResponseListener implements ResponseListener {
    final CountDownLatch latch = new CountDownLatch(1);
    volatile Response response;
    volatile Exception exception;

    @Override
    public void onSuccess(Response response) {
      this.response = response;
      latch.countDown();
    }

    @Override
    public void onFailure(Exception exception) {
      this.exception = exception;
      latch.countDown();
    }
  }
}
