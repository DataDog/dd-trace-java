import datadog.trace.agent.test.AbstractInstrumentationTest
import datadog.trace.agent.test.assertions.SpanMatcher.span
import datadog.trace.agent.test.assertions.TagsMatcher.{defaultTags, error, tag}
import datadog.trace.agent.test.assertions.TraceMatcher.trace
import datadog.trace.agent.test.utils.OkHttpUtils
import datadog.trace.api.DDSpanTypes.HTTP_SERVER
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.test.junit.utils.assertions.Matchers.{is, isNonNull, matches}
import datadog.trace.test.junit.utils.config.WithConfig
import okhttp3.{OkHttpClient, Protocol, Request}
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.{AfterAll, BeforeAll, Test, TestInstance}

import java.util.Collections
import java.util.regex.Pattern

@WithConfig(key = "trace.okhttp.enabled", value = "false")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class AbstractPekkoHttp2ServerInstrumentationTest(binder: PekkoHttp2TestWebServer.Binder)
    extends AbstractInstrumentationTest {

  private val OperationName                   = Pattern.compile("pekko-http\\.request")
  private val ComponentName                   = Pattern.compile("pekko-http-server")
  private var server: PekkoHttp2TestWebServer = _
  private var client: OkHttpClient            = _

  protected def expectedProtocol: Protocol = Protocol.HTTP_1_1

  protected def createClient(): OkHttpClient = OkHttpUtils.client()

  @BeforeAll
  def startServer(): Unit = {
    server = new PekkoHttp2TestWebServer(binder)
    server.start()
    client = createClient()
  }

  @AfterAll
  def stopServer(): Unit = {
    if (server != null) {
      server.stop()
    }
  }

  @Test
  def tracesSuccessfulRequest(): Unit = {
    val url     = server.address().resolve("/success").toURL
    val request = new Request.Builder()
      .url(url)
      .get()
      .build()

    val response = client.newCall(request).execute()
    try {
      assertEquals(expectedProtocol, response.protocol())
      assertEquals(200, response.code())
      assertEquals("success", response.body().string())
    } finally {
      response.close()
    }

    assertTraces(
      trace(
        span()
          .root()
          .operationName(OperationName)
          .`type`(HTTP_SERVER)
          .error(false)
          .tags(
            defaultTags(),
            tag(Tags.COMPONENT, matches(ComponentName)),
            tag(Tags.SPAN_KIND, is(Tags.SPAN_KIND_SERVER)),
            tag(Tags.HTTP_HOSTNAME, is("localhost")),
            tag(Tags.HTTP_METHOD, is("GET")),
            tag(Tags.HTTP_STATUS, is(Integer.valueOf(200))),
            tag(Tags.HTTP_URL, is(url.toString)),
            tag(Tags.HTTP_USER_AGENT, isNonNull())
          )
      )
    )
  }

  @Test
  def tracesThrownHandlerException(): Unit = {
    val url     = server.address().resolve("/exception").toURL
    val request = new Request.Builder()
      .url(url)
      .get()
      .build()

    val response = client.newCall(request).execute()
    try {
      assertEquals(expectedProtocol, response.protocol())
      assertEquals(500, response.code())
    } finally {
      response.close()
    }

    assertTraces(
      trace(
        span()
          .root()
          .operationName(OperationName)
          .`type`(HTTP_SERVER)
          .error(true)
          .tags(
            defaultTags(),
            error(classOf[Exception], "controller exception"),
            tag(Tags.COMPONENT, matches(ComponentName)),
            tag(Tags.SPAN_KIND, is(Tags.SPAN_KIND_SERVER)),
            tag(Tags.HTTP_HOSTNAME, is("localhost")),
            tag(Tags.HTTP_METHOD, is("GET")),
            tag(Tags.HTTP_STATUS, is(Integer.valueOf(500))),
            tag(Tags.HTTP_URL, is(url.toString)),
            tag(Tags.HTTP_USER_AGENT, isNonNull())
          )
      )
    )
  }

  @Test
  def tracesErrorStatusRequest(): Unit = {
    val url     = server.address().resolve("/error-status").toURL
    val request = new Request.Builder()
      .url(url)
      .get()
      .build()

    val response = client.newCall(request).execute()
    try {
      assertEquals(expectedProtocol, response.protocol())
      assertEquals(500, response.code())
    } finally {
      response.close()
    }

    assertTraces(
      trace(
        span()
          .root()
          .operationName(OperationName)
          .`type`(HTTP_SERVER)
          .error(true)
          .tags(
            defaultTags(),
            tag(Tags.COMPONENT, matches(ComponentName)),
            tag(Tags.SPAN_KIND, is(Tags.SPAN_KIND_SERVER)),
            tag(Tags.HTTP_HOSTNAME, is("localhost")),
            tag(Tags.HTTP_METHOD, is("GET")),
            tag(Tags.HTTP_STATUS, is(Integer.valueOf(500))),
            tag(Tags.HTTP_URL, is(url.toString)),
            tag(Tags.HTTP_USER_AGENT, isNonNull())
          )
      )
    )
  }

  @Test
  def propagatesTraceContextHeader(): Unit = {
    val url     = server.address().resolve("/injected-id/ping/42").toURL
    val request = new Request.Builder()
      .url(url)
      .header("x-datadog-trace-id", "123456")
      .get()
      .build()

    val response = client.newCall(request).execute()
    try {
      assertEquals(expectedProtocol, response.protocol())
      assertEquals(200, response.code())
      assertEquals("pong 42 -> 123456", response.body().string())
    } finally {
      response.close()
    }

    assertTraces(
      trace(
        span()
          .operationName(OperationName)
          .`type`(HTTP_SERVER)
          .error(false)
          .tags(
            defaultTags(),
            tag(Tags.COMPONENT, matches(ComponentName)),
            tag(Tags.SPAN_KIND, is(Tags.SPAN_KIND_SERVER)),
            tag(Tags.HTTP_HOSTNAME, is("localhost")),
            tag(Tags.HTTP_METHOD, is("GET")),
            tag(Tags.HTTP_STATUS, is(Integer.valueOf(200))),
            tag(Tags.HTTP_URL, is(url.toString)),
            tag(Tags.HTTP_USER_AGENT, isNonNull())
          )
      )
    )
  }
}

class PekkoHttp2ServerInstrumentationBindFlowTest
    extends AbstractPekkoHttp2ServerInstrumentationTest(
      PekkoHttp2TestWebServer.ServerBuilderBindFlow
    )

class PekkoHttp2ServerInstrumentationBindTest
    extends AbstractPekkoHttp2ServerInstrumentationTest(PekkoHttp2TestWebServer.ServerBuilderBind)

class PekkoHttp2ServerInstrumentationBindSyncTest
    extends AbstractPekkoHttp2ServerInstrumentationTest(
      PekkoHttp2TestWebServer.ServerBuilderBindSync
    )

class PekkoHttp2ServerInstrumentationBindAsyncHttp2Test
    extends AbstractPekkoHttp2ServerInstrumentationTest(
      PekkoHttp2TestWebServer.ServerBuilderBindHttp2
    ) {

  override protected def expectedProtocol: Protocol = Protocol.H2_PRIOR_KNOWLEDGE

  override protected def createClient(): OkHttpClient =
    OkHttpUtils
      .clientBuilder()
      .followRedirects(false)
      .protocols(Collections.singletonList(Protocol.H2_PRIOR_KNOWLEDGE))
      .build()
}
