import datadog.trace.agent.test.base.HttpClientTest
import datadog.trace.agent.test.naming.TestingGenericHttpNamingConventions
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.gateway.RequestContextSlot
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.internal.http.HttpMethod

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan
import static java.util.concurrent.TimeUnit.SECONDS

abstract class OkHttp3AsyncTest extends OkHttp3Test {
  @Override
  int doRequest(String method, URI uri, Map<String, String> headers, String body, Closure callback) {
    final contentType = headers.remove("Content-Type")
    def reqBody = HttpMethod.requiresRequestBody(method) ? RequestBody.create(MediaType.parse(contentType ?: "text/plain"), body) : null
    def request = new Request.Builder()
      .url(uri.toURL())
      .method(method, reqBody)
      .headers(Headers.of(headers))
      .build()

    AtomicReference<Response> responseRef = new AtomicReference()
    AtomicReference<Exception> exRef = new AtomicReference()
    def latch = new CountDownLatch(1)

    client.newCall(request).enqueue(new Callback() {
        void onResponse(Call call, Response response) {
          responseRef.set(response)
          callback?.call(response.body().byteStream())
          latch.countDown()
        }

        void onFailure(Call call, IOException e) {
          exRef.set(e)
          callback?.call(e)
          latch.countDown()
        }
      })
    latch.await(10, SECONDS)
    if (exRef.get() != null) {
      throw exRef.get()
    }
    return responseRef.get().code()
  }

  def "callbacks should carry context with error = #error" () {

    when:
    def captured = noopSpan()
    try {
      TraceUtils.runUnderTrace("parent", {
        doRequest(method, url, ["Datadog-Meta-Lang": "java"], "", { captured = AgentTracer.activeSpan() })
      })
    } catch (Exception e) {
      assert error == true
    }

    then:
    "parent".contentEquals(captured.getOperationName())

    where:
    url                                 | error
    server.address.resolve("/success")  | false
    new URI("http://240.0.0.1")         | true

    method = "GET"
  }

  // APPSEC-72004: a blocked async call must complete the user callback instead of hanging
  def "test appsec client async blocking for #path"() {
    given:
    final client = getClient()
    final request = new Request.Builder()
      .url(server.address.resolve(path).toURL())
      .headers(Headers.of(headers))
      .build()
    final responseRef = new AtomicReference<Response>()
    final failureRef = new AtomicReference<IOException>()
    final latch = new CountDownLatch(1)

    when:
    def (ctx, completed) = runUnderAppSecTrace {
      final appSec = AgentTracer.activeSpan().requestContext.getData(RequestContextSlot.APPSEC) as HttpClientTest.IGCallbacks.Context
      appSec.blockRequestUrlSuffix = '/json'
      client.newCall(request).enqueue(new Callback() {
          void onResponse(Call call, Response response) {
            responseRef.set(response)
            response.close()
            latch.countDown()
          }

          void onFailure(Call call, IOException e) {
            failureRef.set(e)
            latch.countDown()
          }
        })
      return latch.await(5, SECONDS)
    }

    then:
    completed
    failureRef.get() instanceof IOException
    responseRef.get() == null
    !redirect || ctx.responses[0].status == 302

    where:
    path        | headers                                        | redirect
    '/json'     | [:]                                            | false
    '/redirect' | ['X-AppSec-Test': 'true', 'Location': '/json'] | true
  }
}


class OkHttp3AsyncV0ForkedTest extends OkHttp3AsyncTest {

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

class OkHttp3AsyncV1ForkedTest extends OkHttp3AsyncTest implements TestingGenericHttpNamingConventions.ClientV1 {
}
