import datadog.trace.bootstrap.instrumentation.api.AgentSpan
import datadog.appsec.api.blocking.BlockingException
import datadog.trace.agent.test.base.HttpClientTest
import datadog.trace.agent.test.naming.TestingGenericHttpNamingConventions
import datadog.trace.agent.test.naming.TestingOtelHttpSemantics
import datadog.trace.api.gateway.RequestContextSlot
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.instrumentation.okhttp3.OkHttpClientDecorator
import okhttp3.*
import okhttp3.internal.http.HttpMethod
import spock.lang.Timeout

import java.util.concurrent.TimeUnit

abstract class OkHttp3Test extends HttpClientTest {

  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    // disable tracer metrics because it uses OkHttp and class loading is
    // not isolated in tests
    injectSysConfig("trace.stats.computation.enabled", "false")
  }

  @Override
  boolean isTestAgentEnabled() {
    return false
  }

  @Override
  boolean testAppSecClientRequest() {
    true
  }

  @Override
  boolean testAppSecClientRedirect() {
    true
  }

  OkHttpClient getClient() {
    new OkHttpClient.Builder()
      .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .build()
  }

  @Override
  int doRequest(String method, URI uri, Map<String, String> headers, String body, Closure callback) {
    final contentType = headers.remove("Content-Type")
    def reqBody = HttpMethod.requiresRequestBody(method) ? RequestBody.create(MediaType.parse(contentType ?: "text/plain"), body) : null
    def request = new Request.Builder()
      .url(uri.toURL())
      .method(method, reqBody)
      .headers(Headers.of(headers)).build()
    def response = client.newCall(request).execute()
    callback?.call(response.body().byteStream())
    return response.code()
  }


  @Override
  CharSequence component() {
    return OkHttpClientDecorator.DECORATE.component()
  }

  boolean testRedirects() {
    false
  }

  // uses a synchronous call on purpose to assert the BlockingException it throws; the async case,
  // where the callback gets an IOException instead, is covered in OkHttp3AsyncTest (APPSEC-72004)
  def "test appsec client redirect blocking"() {
    given:
    final client = getClient()
    final request = new Request.Builder()
      .url(server.address.resolve('/redirect').toURL())
      .headers(Headers.of(['X-AppSec-Test': 'true', 'Location': '/json']))
      .build()

    when:
    def (ctx, blocked) = runUnderAppSecTrace {
      final appSec = AgentSpan.current().requestContext.getData(RequestContextSlot.APPSEC) as IGCallbacks.Context
      appSec.blockRequestUrlSuffix = '/json'
      try {
        client.newCall(request).execute()
        return null
      } catch (final BlockingException e) {
        return e
      }
    }

    then:
    blocked instanceof BlockingException
    ctx.requests.size() == 2
    ctx.requests[1].url.endsWith('/json')
    ctx.responses.size() == 1
    ctx.responses[0].status == 302
    // the blocked redirect must not keep its connection allocated
    client.connectionPool().connectionCount() == client.connectionPool().idleConnectionCount()
  }

  def "request to agent not traced"() {
    when:
    def status = doRequest(method, url, ["Datadog-Meta-Lang": "java"])

    then:
    status == 200
    assertTraces(1) {
      server.distributedRequestTrace(it)
    }

    where:
    path                                | tagQueryString
    "/success"                          | false
    "/success"                          | true
    "/success?with=params"              | false
    "/success?with=params"              | true
    "/success#with+fragment"            | true
    "/success?with=params#and=fragment" | true

    method = "GET"
    url = server.address.resolve(path)
  }
}

@Timeout(5)
class OkHttp3V0ForkedTest extends OkHttp3Test {

  @Override
  int version() {
    return 0
  }

  @Override
  String service() {
    return null
  }

  @Override
  String operation() {
    return "okhttp.request"
  }
}

@Timeout(5)
class OkHttp3V1ForkedTest extends OkHttp3Test implements TestingGenericHttpNamingConventions.ClientV1 {
}

@Timeout(5)
class OkHttp3OtelSemanticsForkedTest extends OkHttp3Test implements TestingOtelHttpSemantics {

  @Override
  int version() {
    return 0
  }

  @Override
  String service() {
    return null
  }

  @Override
  String operation() {
    return "okhttp.request"
  }
}
