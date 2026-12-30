package dd.trace.instrumentation.springwebflux6.client

import datadog.trace.bootstrap.instrumentation.api.AgentSpan
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import spock.lang.Timeout


@Timeout(5)
class SpringWebfluxHttpClientDoAfterTerminateTest extends SpringWebfluxHttpClientBase {

  @Override
  int doRequest(String method, URI uri, Map<String, String> headers, String body, Closure callback) {
    def hasParent = AgentSpan.current() != null
    def client = createClient(component())
    ClientResponse response = client.method(HttpMethod.valueOf(method))
    .uri(uri)
    .headers {
      h -> headers.forEach({
        key, value -> h.add(key, value)
      })
    }
    .exchangeToMono (Mono::just)
    .doAfterTerminate {
      runnable ->
      callback?.call()
    }
    .block()

    if (hasParent) {
      blockUntilChildSpansFinished(callback ? 3 : 2)
    }

    check()

    response.statusCode().value()
  }

  @Override
  WebClient createClient(CharSequence component) {
    return WebClient.builder().build()
  }

  @Override
  void check() {
  }
}
