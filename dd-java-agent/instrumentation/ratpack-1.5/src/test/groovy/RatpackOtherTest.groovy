import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.agent.test.utils.OkHttpUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.appsec.route.NormalizedRouteHelper
import datadog.trace.bootstrap.instrumentation.api.Tags
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import ratpack.groovy.test.embed.GroovyEmbeddedApp
import ratpack.path.PathBinding

import static datadog.trace.test.util.PlatformTestUtils.normalizeLocalhostHostname
import static datadog.trace.test.util.PlatformTestUtils.normalizeLocalhostUrl

class RatpackOtherTest extends InstrumentationSpecification {

  OkHttpClient client = OkHttpUtils.client()

  def "test bindings for #path"() {
    setup:
    def app = GroovyEmbeddedApp.ratpack {
      handlers {
        prefix("a") {
          all {
            context.render(context.get(PathBinding).description)
          }
        }
        prefix("b/::\\d+") {
          all {
            context.render(context.get(PathBinding).description)
          }
        }
        prefix("c/:val?") {
          all {
            context.render(context.get(PathBinding).description)
          }
        }
        prefix("d/:val") {
          all {
            context.render(context.get(PathBinding).description)
          }
        }
        prefix("e/:val?:\\d+") {
          all {
            context.render(context.get(PathBinding).description)
          }
        }
        prefix("f/:val:\\d+") {
          all {
            context.render(context.get(PathBinding).description)
          }
        }
      }
    }
    def request = new Request.Builder()
      .url(HttpUrl.get(app.address).newBuilder().addPathSegments(path).build())
      .get()
      .build()

    when:
    def resp = client.newCall(request).execute()

    then:
    resp.code() == 200
    resp.body.string() == route

    assertTraces(1) {
      trace(2) {
        span {
          resourceName "GET /$route"
          operationName "netty.request"
          spanType DDSpanTypes.HTTP_SERVER
          parent()
          errored false
          tags {
            "$Tags.COMPONENT" "netty"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "$Tags.PEER_HOST_IPV4" "127.0.0.1"
            "$Tags.PEER_PORT" Integer
            "$Tags.HTTP_URL" {
              normalizeLocalhostUrl(it as String) ==
                normalizeLocalhostUrl("${app.address.resolve(path)}")
            }
            "$Tags.HTTP_HOSTNAME" {
              normalizeLocalhostHostname(it as String) ==
                normalizeLocalhostHostname("${app.address.host}")
            }
            "$Tags.HTTP_METHOD" "GET"
            "$Tags.HTTP_STATUS" 200
            "$Tags.HTTP_ROUTE" "/$route"
            "$NormalizedRouteHelper.NORMALIZED_ROUTE_TAG" normalizedRoute
            "$Tags.HTTP_USER_AGENT" String
            "$Tags.HTTP_CLIENT_IP" "127.0.0.1"
            "$Tags.NETWORK_CLIENT_IP" "127.0.0.1"
            defaultTags()
          }
        }
        span {
          resourceName "GET /$route"
          operationName "ratpack.handler"
          spanType DDSpanTypes.HTTP_SERVER
          childOf(span(0))
          errored false
          tags {
            "$Tags.COMPONENT" "ratpack"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
            "$Tags.PEER_HOST_IPV4" "127.0.0.1"
            "$Tags.PEER_PORT" Integer
            "$Tags.HTTP_URL" {
              normalizeLocalhostUrl(it as String) ==
                normalizeLocalhostUrl("${app.address.resolve(path)}")
            }
            "$Tags.HTTP_HOSTNAME" {
              normalizeLocalhostHostname(it as String) ==
                normalizeLocalhostHostname("${app.address.host}")
            }
            "$Tags.HTTP_METHOD" "GET"
            "$Tags.HTTP_STATUS" 200
            "$Tags.HTTP_ROUTE" "/$route"
            "$NormalizedRouteHelper.NORMALIZED_ROUTE_TAG" normalizedRoute
            "$Tags.HTTP_CLIENT_IP" "127.0.0.1"
            "$Tags.NETWORK_CLIENT_IP" "127.0.0.1"
            defaultTags()
          }
        }
      }
    }

    where:
    path    | route           | normalizedRoute
    "a"     | "a"             | "/a"
    "b/123" | "b/::\\d+"      | "/b/{param1}"
    "c"     | "c/:val?"       | "/c"
    "c/123" | "c/:val?"       | "/c/{val}"
    "c/foo" | "c/:val?"       | "/c/{val}"
    "d/123" | "d/:val"        | "/d/{val}"
    "d/foo" | "d/:val"        | "/d/{val}"
    "e"     | "e/:val?:\\d+"  | "/e"
    "e/123" | "e/:val?:\\d+"  | "/e/{val}"
    "e/foo" | "e/:val?:\\d+"  | "/e/{param1}" // optional absent, "foo" is the unbound remainder
    "f/123" | "f/:val:\\d+"   | "/f/{val}"
  }
}
