package server

import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.BODY_MULTIPART
import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.ERROR
import static org.junit.jupiter.api.Assumptions.assumeTrue
import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.EXCEPTION
import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.LOGIN
import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.NOT_FOUND
import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.PATH_PARAM
import static datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint.SUCCESS

import datadog.trace.agent.test.asserts.TraceAssert
import datadog.trace.agent.test.base.HttpServer
import datadog.trace.agent.test.base.HttpServerTest
import datadog.trace.agent.test.naming.TestingNettyHttpNamingConventions
import datadog.trace.agent.test.naming.TestingOtelHttpSemantics
import datadog.trace.api.Config
import datadog.trace.api.DDTags
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import datadog.trace.api.DDSpanTypes
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.instrumentation.netty41.server.NettyHttpServerDecorator
import datadog.trace.instrumentation.vertx_4_0.server.VertxDecorator
import io.vertx.core.AbstractVerticle
import io.vertx.core.Vertx

class VertxHttpServerForkedTest extends HttpServerTest<Vertx> {

  @Override
  HttpServer server() {
    return new VertxServer(verticle(), routerBasePath())
  }

  protected Class<AbstractVerticle> verticle() {
    VertxTestServer
  }

  String routerBasePath() {
    return "/"
  }

  @Override
  String component() {
    return NettyHttpServerDecorator.DECORATE.component()
  }

  @Override
  String expectedOperationName() {
    "netty.request"
  }

  @Override
  protected boolean enabledFinishTimingChecks() {
    true
  }

  @Override
  String testPathParam() {
    routerBasePath() + "path/:id/param"
  }

  @Override
  boolean testExceptionBody() {
    // Vertx wraps the exception
    false
  }

  @Override
  Map<String, ?> expectedIGPathParams() {
    [id: '123']
  }

  @Override
  boolean testRequestBody() {
    true
  }

  @Override
  boolean testBodyUrlencoded() {
    true
  }

  @Override
  boolean testBodyMultipart() {
    true
  }

  @Override
  boolean testBodyFilenames() {
    true
  }

  @Override
  boolean testBodyFilesContent() {
    true
  }

  @Override
  boolean testBodyFilesContentOrdering() {
    false
  }

  // fileUploads() returns a HashSet in Vert.x: check count instead of which specific file is excluded
  def 'test instrumentation gateway file upload content max files limit count'() {
    setup:
    assumeTrue(testBodyFilesContent())
    def maxFilesToInspect = Config.get().getAppSecConfig().maxFileContentCount()
    def bodyBuilder = new MultipartBody.Builder().setType(MultipartBody.FORM)
    (1..maxFilesToInspect + 1).each { i ->
      bodyBuilder.addFormDataPart("file${i}", "file${i}.bin",
        RequestBody.create(MediaType.parse('application/octet-stream'), "content_of_file_${i}"))
    }
    def httpRequest = request(BODY_MULTIPART, 'POST', bodyBuilder.build()).build()
    def response = client.newCall(httpRequest).execute()

    when:
    TEST_WRITER.waitForTraces(1)

    then:
    TEST_WRITER.get(0).any { span ->
      def tag = span.getTag('request.body.files_content') as String
      tag != null && tag.count('content_of_file_') == maxFilesToInspect
    }

    cleanup:
    response.close()
  }

  @Override
  boolean testBodyJson() {
    true
  }

  @Override
  boolean testResponseBodyJson() {
    true
  }

  @Override
  boolean testBlocking() {
    true
  }

  @Override
  boolean testEncodedQuery() {
    true
  }

  @Override
  boolean testBlockingOnResponse() {
    true
  }

  @Override
  boolean testBlockFailure() {
    true
  }

  @Override
  BlockFailureVariant blockFailureVariant() {
    // Path params are published by the vert.x-web instrumentation itself, whereas request headers
    // are published (and blocked on) by the underlying netty instrumentation.
    BlockFailureVariant.PATH_PARAMS
  }

  @Override
  boolean isRequestBodyNoStreaming() {
    true
  }

  @Override
  Class<? extends Exception> expectedExceptionType() {
    return RuntimeException
  }

  boolean testExceptionTag() {
    true
  }

  @Override
  boolean hasDecodedResource() {
    return false
  }

  @Override
  int spanCount(ServerEndpoint endpoint) {
    if (endpoint == NOT_FOUND) {
      return super.spanCount(endpoint) - 1
    }
    return super.spanCount(endpoint)
  }

  @Override
  boolean hasHandlerSpan() {
    true
  }

  @Override
  boolean testSessionId() {
    true
  }

  @Override
  Serializable expectedServerSpanRoute(ServerEndpoint endpoint) {
    switch (endpoint) {
      case LOGIN:
      case NOT_FOUND:
        return null
      case PATH_PARAM:
        return testPathParam()
      default:
        return routerBasePath() + endpoint.relativePath()
    }
  }

  @Override
  Serializable expectedNormalizedRoute(ServerEndpoint endpoint) {
    def route = endpoint == PATH_PARAM ? routerBasePath() + "path/{id}/param" : expectedServerSpanRoute(endpoint)
    normalizedRouteOf('', route)
  }

  @Override
  void handlerSpan(TraceAssert trace, ServerEndpoint endpoint = SUCCESS) {
    if (endpoint == NOT_FOUND) {
      return
    }
    trace.span {
      serviceName expectedServiceName()
      operationName "vertx.route-handler"
      spanType DDSpanTypes.HTTP_SERVER
      errored endpoint == ERROR || endpoint == EXCEPTION
      childOfPrevious()
      tags {
        "$Tags.COMPONENT" VertxDecorator.DECORATE.component()
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
        "$Tags.HTTP_STATUS" Integer
        if (endpoint == EXCEPTION && this.testExceptionTag()) {
          errorTags(RuntimeException, EXCEPTION.body)
        } else if (Config.get().isTraceOtelSemanticsEnabled() && endpoint == ERROR) {
          "$DDTags.ERROR_TYPE" endpoint.status.toString()
        }
        defaultTags()
      }
    }
  }
}

class VertxHttpServerWorkerForkedTest extends VertxHttpServerForkedTest {
  @Override
  HttpServer server() {
    return new VertxServer(verticle(), routerBasePath(), true)
  }
}

class VertxHttpServerOtelSemanticsForkedTest extends VertxHttpServerForkedTest implements TestingNettyHttpNamingConventions.ServerV0, TestingOtelHttpSemantics {
}
