package dd.trace.instrumentation.springwebflux.client

import datadog.trace.agent.test.asserts.TraceAssert
import datadog.trace.agent.test.base.HttpClientTest
import datadog.trace.agent.test.naming.TestingGenericHttpNamingConventions
import datadog.trace.api.Config
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.KnownTags
import datadog.trace.bootstrap.instrumentation.api.OtelHttpSemantics
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.bootstrap.instrumentation.api.URIUtils
import datadog.trace.instrumentation.netty41.client.NettyHttpClientDecorator
import datadog.trace.instrumentation.springwebflux.client.SpringWebfluxHttpClientDecorator
import io.netty.channel.Channel
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.client.ClientRequest
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.ExchangeFilterFunction
import org.springframework.web.reactive.function.client.ExchangeFunction
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan

abstract class SpringWebfluxHttpClientBase extends HttpClientTest implements TestingGenericHttpNamingConventions.ClientV0 {

  abstract WebClient createClient(CharSequence component)

  abstract void check()

  @Override
  protected Long testServerIdleTimeoutMillis() {
    // Jetty's default 30-second idle timeout slows tests that wait for the server to close
    // a connection, such as when the client drains a HEAD response.
    // With small timeout Jetty could close a new connection before reading the first GET in CI.
    return 1_000L
  }

  @Override
  int doRequest(String method, URI uri, Map<String, String> headers, String body, Closure callback) {
    def hasParent = activeSpan() != null
    def client = createClient(component())
    ClientResponse response = client.method(HttpMethod.resolve(method))
      .uri(uri)
      .headers { h -> headers.forEach({ key, value -> h.add(key, value) }) }
      .exchange()
      .doAfterSuccessOrError { res, ex ->
        callback?.call()
      }
      .block()

    if (hasParent) {
      blockUntilChildSpansFinished(callback ? 3 : 2)
    }

    check()

    consumeResponse(response)
  }

  protected static int consumeResponse(ClientResponse response) {
    int status = response.statusCode().value()
    Channel channel = responseChannel(response)
    response.bodyToMono(Void).block()
    // Body completion can occur inside channelRead, before channelReadComplete is fired.
    channel.eventLoop().submit({} as Runnable).sync()
    return status
  }

  private static Channel responseChannel(ClientResponse response) {
    def clientHttpResponse = field(response, "response")
    def nettyResponse = field(clientHttpResponse, "response")
    return nettyResponse.channel()
  }

  private static Object field(Object target, String name) {
    def field = target.class.getDeclaredField(name)
    field.accessible = true
    return field.get(target)
  }

  @Override
  CharSequence component() {
    return SpringWebfluxHttpClientDecorator.DECORATE.component()
  }

  @Override
  protected boolean expectsPathwayHash() {
    // The Netty span carries the pathway hash.
    false
  }

  @Override
  // parent spanRef must be cast otherwise it breaks debugging classloading (junit loads it early)
  void clientSpan(
    TraceAssert trace,
    Object parentSpan,
    String method = "GET",
    boolean renameService = false,
    boolean tagQueryString = false,
    URI uri = server.address.resolve("/success"),
    Integer status = 200,
    boolean error = false,
    Throwable exception = null,
    boolean ignorePeer = false,
    Map<String, Serializable> extraTags = null) {

    def otelSemantics = Config.get().isTraceOtelSemanticsEnabled()
    def leafParentId = trace.spanAssertCount.get()
    super.clientSpan(trace, parentSpan, method, renameService, tagQueryString, uri, status, error, exception, ignorePeer, extraTags)
    if (!exception) {
      def expectedQuery = tagQueryString ? uri.query : null
      def expectedUrl = URIUtils.buildURL(uri.scheme, uri.host, uri.port, uri.path)
      if (expectedQuery != null && !expectedQuery.empty) {
        expectedUrl = "$expectedUrl?$expectedQuery"
      }
      trace.span {
        childOf(trace.span(leafParentId))
        if (renameService) {
          serviceName("localhost")
        }
        operationName NettyHttpClientDecorator.DECORATE.operationName()
        resourceName otelSemantics ? OtelHttpSemantics.spanNameMethod(method) : "$method $uri.path"
        spanType DDSpanTypes.HTTP_CLIENT
        errored otelSemantics && status != null && status >= 400 ? true : error
        measured true
        tags {
          "$Tags.COMPONENT" NettyHttpClientDecorator.DECORATE.component()
          "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
          "$Tags.PEER_HOSTNAME" "localhost"
          "$Tags.PEER_PORT" uri.port
          "$Tags.PEER_HOST_IPV4" { it == null || it == "127.0.0.1" } // Optional
          "$Tags.HTTP_URL" expectedUrl
          "$Tags.HTTP_METHOD" method
          if (status) {
            "$Tags.HTTP_STATUS" status
          }
          if (otelSemantics) {
            "$KnownTags.HTTP_QUERY_STRING_NAME" null
            "$DDTags.HTTP_FRAGMENT" null
          } else if (tagQueryString) {
            "$DDTags.HTTP_QUERY" expectedQuery
            "$DDTags.HTTP_FRAGMENT" { it == null || it == uri.fragment } // Optional
          }
          if (exception) {
            errorTags(exception.class, exception.message)
          } else if (otelSemantics && status != null && status >= 400) {
            "$DDTags.ERROR_TYPE" status.toString()
          }
          if (this.isDataStreamsEnabled()) {
            "$DDTags.PATHWAY_HASH" String
          }
          if (otelSemantics) {
            defaultTagsNoPeerService()
          } else {
            defaultTags()
          }
          if (extraTags) {
            it.addTags(extraTags)
          }
        }
      }
    }
  }

  @Override
  int size(int size) {
    return size + 1
  }

  boolean testRedirects() {
    false
  }

  boolean testConnectionFailure() {
    false
  }

  boolean testRemoteConnection() {
    // FIXME: figure out how to configure timeouts.
    false
  }

  static class CollectingFilter implements ExchangeFilterFunction {
    volatile String collected = ""
    volatile int count = 0

    @Override
    Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
      def span = activeSpan()
      collected += span == null ? "null:" : String.valueOf(span.getTag(Tags.COMPONENT)) + ":"
      count += 1
      return next.exchange(request)
    }
  }
}
