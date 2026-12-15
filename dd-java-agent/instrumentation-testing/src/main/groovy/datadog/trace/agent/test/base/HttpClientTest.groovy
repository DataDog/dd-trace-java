package datadog.trace.agent.test.base


import datadog.appsec.api.blocking.BlockingContentType
import datadog.trace.agent.test.asserts.TagsAssert
import datadog.trace.agent.test.asserts.TraceAssert
import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.agent.test.server.http.HttpProxy
import datadog.trace.api.Config
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.KnownTags
import datadog.trace.api.appsec.HttpClientRequest
import datadog.trace.api.appsec.HttpClientResponse
import datadog.trace.api.config.TracerConfig
import datadog.trace.api.datastreams.DataStreamsContext
import datadog.trace.api.datastreams.DataStreamsTags
import datadog.trace.api.gateway.Events
import datadog.trace.api.gateway.Flow
import datadog.trace.api.gateway.RequestContext
import datadog.trace.api.gateway.RequestContextSlot
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.bootstrap.instrumentation.api.OtelHttpSemantics
import datadog.trace.bootstrap.instrumentation.api.TagContext
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.bootstrap.instrumentation.api.URIUtils
import datadog.trace.core.DDSpan
import datadog.trace.core.datastreams.StatsGroup
import datadog.trace.test.util.Flaky
import spock.lang.AutoCleanup
import spock.lang.IgnoreIf
import spock.lang.Requires
import spock.lang.Shared

import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.function.BiFunction

import static datadog.trace.agent.test.server.http.TestHttpServer.httpServer
import static datadog.trace.agent.test.utils.PortUtils.UNUSABLE_PORT
import static datadog.trace.agent.test.utils.TraceUtils.basicSpan
import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace
import static datadog.trace.api.config.TraceInstrumentationConfig.HTTP_CLIENT_HOST_SPLIT_BY_DOMAIN
import static datadog.trace.api.config.TraceInstrumentationConfig.HTTP_CLIENT_TAG_QUERY_STRING
import static datadog.trace.api.config.TracerConfig.HEADER_TAGS
import static datadog.trace.api.config.TracerConfig.REQUEST_HEADER_TAGS
import static datadog.trace.api.config.TracerConfig.RESPONSE_HEADER_TAGS
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.get

abstract class HttpClientTest extends VersionedNamingTestBase {
  protected static final BODY_METHODS = ["POST", "PUT"]
  protected static final int CONNECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(3) as int
  protected static final int READ_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(5) as int
  protected static final BASIC_AUTH_KEY = "custom_authorization_header"
  protected static final BASIC_AUTH_VAL = "plain text auth token"
  /** Expected DSM tags for HTTP client checkpoints, built from the current base hash. */
  protected static DataStreamsTags dsmEdgeTags() {
    DataStreamsContext.forHttpClient().tags()
  }

  @AutoCleanup
  @Shared
  def server = httpServer(testServerIdleTimeoutMillis()) {
    handlers {
      prefix("success") {
        handleDistributedRequest()
        String msg = "Hello."
        response.status(200).send(msg)
      }
      prefix("error") {
        handleDistributedRequest()
        String msg = "Sorry."
        response.status(500).send(msg)
      }
      prefix("redirect") {
        handleDistributedRequest()
        redirect(server.address.resolve(request.getHeader('Location') ?: "/success").toURL().toString())
      }
      prefix("another-redirect") {
        handleDistributedRequest()
        redirect(server.address.resolve("/redirect").toURL().toString())
      }
      prefix("circular-redirect") {
        handleDistributedRequest()
        redirect(server.address.resolve("/circular-redirect").toURL().toString())
      }
      prefix("secured") {
        handleDistributedRequest()
        if (request.headers.get(BASIC_AUTH_KEY) == BASIC_AUTH_VAL) {
          response.status(200).send("secured string under basic auth")
        } else {
          response.status(401).send("Unauthorized")
        }
      }
      prefix("to-secured") {
        handleDistributedRequest()
        redirect(server.address.resolve("/secured").toURL().toString())
      }
      prefix("respond-with-header") {
        handleDistributedRequest()
        String msg = "Hello."
        response.status(200)
        .addHeader('x-datadog-test-response-header', 'baz')
        .send(msg)
      }
      prefix("/timeout") {
        Thread.sleep(10_000)
        throw new IllegalStateException("Should never happen")
      }
      prefix("/json") {
        // echo if input is json
        final responseBody = request.getContentType() == 'application/json' ? request.body : '{"goodbye": "world!"}'.bytes
        response
        .status(200)
        .addHeader('Content-Type', 'application/json')
        .addHeader('X-AppSec-Test', 'true')
        .sendWithType('application/json', responseBody)
      }
    }
  }

  protected Long testServerIdleTimeoutMillis() {
    return null
  }

  @AutoCleanup
  @Shared
  def proxy = new HttpProxy(server.secureAddress)

  @Shared
  ProxySelector proxySelector

  String component = component()

  @Override
  boolean isDataStreamsEnabled() {
    true
  }

  protected boolean expectsPathwayHash() {
    true
  }

  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    // we inject this config because it's statically assigned and we cannot inject this at test level without forking
    // not starting with "/" made full url (http://..) matching but not the path portion (because starting with /)
    // this settings should not affect test results
    injectSysConfig(TracerConfig.TRACE_HTTP_CLIENT_PATH_RESOURCE_NAME_MAPPING, "**/success:*")

    injectSysConfig(HEADER_TAGS, 'x-datadog-test-both-header:both_header_tag')
    injectSysConfig(REQUEST_HEADER_TAGS, 'x-datadog-test-request-header:request_header_tag')
    // We don't inject a matching response header tag here since it would be always on and show up in all the tests
  }

  def setupSpec() {
    List<Proxy> proxyList = Collections.singletonList(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("localhost", proxy.port)))
    proxySelector = new ProxySelector() {
      @Override
      List<Proxy> select(URI uri) {
        if (uri.fragment == "proxy") {
          return proxyList
        }
        return getDefault().select(uri)
      }

      @Override
      void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        getDefault().connectFailed(uri, sa, ioe)
      }
    }

    // Register the Instrumentation Gateway callbacks
    def ss = get().getSubscriptionService(RequestContextSlot.APPSEC)
    def callbacks = new IGCallbacks()
    Events<?> events = Events.get()
    ss.registerCallback(events.httpClientRequest(), callbacks.httpClientRequestCb)
    ss.registerCallback(events.httpClientResponse(), callbacks.httpClientResponseCb)
    ss.registerCallback(events.httpClientSampling(), callbacks.httpClientBodySamplingCb)
  }

  /**
   * Make the request and return the status code response
   * @param method
   * @return
   */
  abstract int doRequest(String method, URI uri, Map<String, String> headers = [:], String body = "", Closure callback = null)

  String keyStorePath() {
    server.keystorePath
  }

  static String keyStorePassword() {
    "datadog"
  }

  abstract CharSequence component()

  Integer statusOnRedirectError() {
    return null
  }

  def "basic #method request #path - tagQueryString=#tagQueryString"() {
    when:
    injectSysConfig(HTTP_CLIENT_TAG_QUERY_STRING, "$tagQueryString")
    def status = doRequest(method, url)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(2) {
      trace(size(1)) {
        clientSpan(it, null, method, false, tagQueryString, url)
      }
      server.distributedRequestTrace(it, trace(0).last())
    }
    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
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

  // IBM JVM has different protocol support for TLS
  @Requires({
    !System.getProperty("java.vm.name").contains("IBM J9 VM")
  })
  @IgnoreIf({
    !instance.testSecure()
  })
  def "basic secure #method request"() {
    when:
    def status = doRequest(method, url)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(2) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, url)
      }
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method | _
    "GET"  | _
    "POST" | _

    path = "/success"
    url = server.secureAddress.resolve(path)
  }

  // IBM JVM has different protocol support for TLS
  @Requires({
    !System.getProperty("java.vm.name").contains("IBM J9 VM")
  })
  @IgnoreIf({
    !(instance.testSecure() && instance.testProxy())
  })
  def "secure #method proxied request"() {
    when:
    def status = runUnderTrace("parent") {
      doRequest(method, url, [:], body)
    }
    println("RESPONSE: $status")
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    TEST_WRITER
    assertTraces(2) {
      def remoteParentSpan = null
      trace(size(3)) {
        sortSpansByStart()
        remoteParentSpan = span(2)
        basicSpan(it, "parent")
        clientSpan(it, span(0), "CONNECT", false, false, new URI("http://localhost:$server.secureAddress.port/"))
        clientSpan(it, span(0), method, false, false, url)
      }
      server.distributedRequestTrace(it, remoteParentSpan)
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method << BODY_METHODS
    url = server.secureAddress.resolve("/success#proxy") // fragment indicates the request should be proxied.
    body = (1..10000).join(" ")
  }

  @Flaky(suites = ["ApacheHttpAsyncClient5NamingV0Test"])
  def "basic #method request with parent"() {
    when:
    def status = runUnderTrace("parent") {
      doRequest(method, server.address.resolve("/success"), [:], body)
    }
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(2) {
      sortSpansByStart()
      trace(size(2)) {
        sortSpansByStart()
        basicSpan(it, "parent")
        clientSpan(it, span(0), method)
      }
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method << BODY_METHODS
    body = (1..10000).join(" ")
  }

  @Flaky(suites = ["ApacheHttpAsyncClient5NamingV0Test"])
  def "server error request with parent"() {
    setup:
    def uri = server.address.resolve("/error")

    when:
    def status = runUnderTrace("parent") {
      doRequest(method, uri)
    }
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 500
    assertTraces(2) {
      sortSpansByStart()
      trace(size(2)) {
        sortSpansByStart()
        basicSpan(it, "parent")
        clientSpan(it, span(0), method, false, false, uri, 500, false) // not an error.
      }
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method | _
    "GET"  | _
    "POST" | _
  }

  @Flaky(suites = ["ApacheHttpAsyncClient5NamingV0Test"])
  def "client error request with parent"() {
    setup:
    def uri = server.address.resolve("/secured")

    when:
    def status = runUnderTrace("parent") {
      doRequest(method, uri)
    }
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 401
    assertTraces(2) {
      sortSpansByStart()
      trace(size(2)) {
        sortSpansByStart()
        basicSpan(it, "parent")
        clientSpan(it, span(0), method, false, false, uri, 401, true)
      }
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method | _
    "GET"  | _
    "POST" | _
  }

  //FIXME: add tests for POST with large/chunked data

  def "basic #method request with split-by-domain"() {
    when:
    injectSysConfig(HTTP_CLIENT_HOST_SPLIT_BY_DOMAIN, "true")
    def status = doRequest(method, server.address.resolve("/success"))
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(2) {
      trace(size(1)) {
        clientSpan(it, null, method, true)
      }
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "HEAD"
  }

  def "trace request without propagation"() {
    when:
    injectSysConfig(HTTP_CLIENT_HOST_SPLIT_BY_DOMAIN, "$renameService")
    def status = runUnderTrace("parent") {
      doRequest(method, server.address.resolve("/success"), ["is-dd-server": "false"])
    }
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    // only one trace (client).
    assertTraces(1) {
      trace(size(2)) {
        sortSpansByStart()
        basicSpan(it, "parent")
        clientSpan(it, span(0), method, renameService)
      }
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "GET"
    renameService << [false, true]
  }

  @Flaky(value = 'Futures timed out after [1 second]', suites = ['PlayWSClientTest'])
  @IgnoreIf({
    !instance.testCallbackWithParent()
  })
  def "trace request with callback and parent"() {
    given:
    def method = 'GET'

    when:
    def status = runUnderTrace("parent") {
      doRequest(method, server.address.resolve("/success"), ["is-dd-server": "false"], "") {
        runUnderTrace("child") {
          blockUntilChildSpansFinished(1)
        }
      }
    }
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    // only one trace (client).
    assertTraces(1) {
      sortSpansByStart()
      trace(size(3)) {
        sortSpansByStart()
        basicSpan(it, "parent")
        clientSpan(it, span(0), method)
        basicSpan(it, "child", span(0))
      }
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }
  }

  def "trace request with callback and no parent"() {
    when:
    def status = doRequest(method, server.address.resolve("/success"), ["is-dd-server": "false"], "") {
      runUnderTrace("callback") {
        // FIXME: since in async we may not have the other trace report until the callback is done
        //  we should add a test method to detect that the other trace is finished but waiting for
        //  references to clear out in order to validate the behavior that the client spans are
        //  finished regardless of the callback operation
        // PendingTrace.pendingTraces(1) or TEST_WRITER.waitForPendingTraces(1)
      }
    }

    TEST_WRITER.waitForTraces(2)

    // Java 7 CopyOnWrite lists cannot be sorted in place
    List<List<DDSpan>> traces = TEST_WRITER.toList()
    traces.sort({
      t1, t2 ->
      return t1[0].startTimeNano <=> t2[0].startTimeNano
    })
    for (int i = 0; i < traces.size(); i++) {
      TEST_WRITER.set(i, traces.get(i))
    }
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    // only one trace (client).
    assertTraces(2) {
      trace(size(1)) {
        clientSpan(it, null, method)
      }
      trace(1) {
        basicSpan(it, "callback")
      }
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "GET"
  }

  @IgnoreIf({
    !instance.testRedirects()
  })
  def "basic #method request with 1 redirect"() {
    // TODO quite a few clients create an extra span for the redirect
    // This test should handle both types or we should unify how the clients work

    given:
    def uri = server.address.resolve("/redirect")

    when:
    def status = doRequest(method, uri)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(3) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, uri)
      }
      server.distributedRequestTrace(it, trace(0).last())
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "GET"
  }

  @IgnoreIf({
    !instance.testRedirects()
  })
  def "basic #method request with 2 redirects"() {
    given:
    def uri = server.address.resolve("/another-redirect")

    when:
    def status = doRequest(method, uri)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(4) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, uri)
      }
      server.distributedRequestTrace(it, trace(0).last())
      server.distributedRequestTrace(it, trace(0).last())
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "GET"
  }

  @IgnoreIf({
    !(instance.testRedirects() && instance.testCircularRedirects())
  })
  def "basic #method request with circular redirects"() {
    given:
    def uri = server.address.resolve("/circular-redirect")

    when:
    doRequest(method, uri)//, ["is-dd-server": "false"])

    then:
    def ex = thrown(Exception)
    def thrownException = ex instanceof ExecutionException ? ex.cause : ex

    and:
    assertTraces(3) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, uri, statusOnRedirectError(), true, thrownException)
      }
      server.distributedRequestTrace(it, trace(0).last())
      server.distributedRequestTrace(it, trace(0).last())
    }

    where:
    method = "GET"
  }

  @IgnoreIf({
    !instance.testRedirects()
  })
  def "redirect #method to secured endpoint copies auth header"() {
    given:
    def uri = server.address.resolve("/to-secured")

    when:
    def status = doRequest(method, uri, [(BASIC_AUTH_KEY): BASIC_AUTH_VAL])
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(3) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, uri)
      }
      server.distributedRequestTrace(it, trace(0).last())
      server.distributedRequestTrace(it, trace(0).last())
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "GET"
  }

  @IgnoreIf({
    !instance.testConnectionFailure()
  })
  def "connection error (unopened port)"() {
    given:
    def uri = new URI("http://localhost:$UNUSABLE_PORT/")

    when:
    runUnderTrace("parent") {
      doRequest(method, uri)
    }

    then:
    def ex = thrown(Exception)
    def thrownException = ex instanceof ExecutionException ? ex.cause : ex

    and:
    assertTraces(1) {
      trace(2) {
        sortSpansByStart()
        basicSpan(it, "parent", null, thrownException)
        clientSpan(it, span(0), method, false, false, uri, null, true, thrownException)
      }
    }

    where:
    method = "GET"
  }

  @IgnoreIf({
    !instance.testRemoteConnection()
  })
  def "connection error non routable address"() {
    given:
    def uri = new URI("https://192.0.2.1/")

    when:
    runUnderTrace("parent") {
      doRequest(method, uri)
    }

    then:
    def ex = thrown(Exception)
    def thrownException = ex instanceof ExecutionException ? ex.cause : ex
    assertTraces(1) {
      trace(size(2)) {
        sortSpansByStart()
        basicSpan(it, "parent", null, thrownException)
        clientSpan(it, span(0), method, false, false, uri, null, true, thrownException)
      }
    }

    where:
    method = "HEAD"
  }

  // IBM JVM has different protocol support for TLS
  @Requires({
    !System.getProperty("java.vm.name").contains("IBM J9 VM")
  })
  @IgnoreIf({
    !instance.testRemoteConnection()
  })
  def "test https request"() {
    given:
    def uri = new URI("https://www.google.com/")

    when:
    def status = doRequest(method, uri)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(1) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, uri)
      }
    }

    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method = "HEAD"
  }

  def "test request header #header tag mapping"() {
    when:
    def url = server.address.resolve("/success")
    def status = doRequest(method, url, [(header): value])
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(2) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, url, status, false, null, false, tags)
      }
      server.distributedRequestTrace(it, trace(0).last(), tags)
    }
    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method | header                           | value     | tags
    'GET'  | 'X-Datadog-Test-Both-Header'     | 'foo'     | [ 'both_header_tag': 'foo' ]
    'GET'  | 'X-Datadog-Test-Request-Header'  | 'bar'     | [ 'request_header_tag': 'bar' ]
    'GET'  | 'X-Datadog-Test-Both-Header'     | 'bar,baz' | [ 'both_header_tag': 'bar,baz' ]
    'GET'  | 'X-Datadog-Test-Request-Header'  | 'foo,bar' | [ 'request_header_tag': 'foo,bar' ]
  }

  def "test response header #header tag mapping"() {
    when:
    injectSysConfig(RESPONSE_HEADER_TAGS, "$header:$mapping")
    def url = server.address.resolve("/respond-with-header")
    def status = doRequest(method, url)
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }

    then:
    status == 200
    assertTraces(2) {
      trace(size(1)) {
        clientSpan(it, null, method, false, false, url, status, false, null, false, tags)
      }
      server.distributedRequestTrace(it, trace(0).last())
    }
    and:
    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.waitForGroup {
        it.parentHash == 0
      }
      verifyAll(first) {
        getTags() == dsmEdgeTags()
      }
    }

    where:
    method | header                           | mapping               | tags
    'GET'  | 'X-Datadog-Test-Response-Header' | 'response_header_tag' | [ 'response_header_tag': 'baz' ]
  }


  @IgnoreIf({
    !instance.testAppSecClientRequest()
  })
  void 'test appsec client request analysis'() {
    given:
    final url = server.address.resolve(endpoint)

    when:
    def (ctx, status) = runUnderAppSecTrace {
      doRequest(method, url, ['Content-Type': contentType] + headers, body) {
        InputStream response ->
        assert response.text == body
      }
    }

    then:
    status == 200
    final request = ctx.requests.first()
    request.method == method
    request.url == url.toString()
    request.body.bytes == body.bytes
    headers.each {
      assert request.headers[it.key] == [it.value]
    }

    final response = ctx.responses.first()
    response.status == 200
    response.body.bytes == body.bytes
    headers.each {
      assert response.headers[it.key] == [it.value]
    }

    where:
    endpoint | method | contentType        | headers                   | body
    '/json'  | 'POST' | 'application/json' | ['X-AppSec-Test': 'true'] | '{"hello": "world!" }'
  }

  @IgnoreIf({
    !instance.testAppSecClientRedirect()
  })
  void 'test appsec client redirect analysis'() {
    given:
    final url = server.address.resolve(endpoint)

    when:
    def (ctx, status) = runUnderAppSecTrace {
      doRequest(method, url, ['Content-Type': contentType] + headers, requestBody)
    }

    then:
    status == 200

    def (initialRequest, redirectRequest) = ctx.requests
    initialRequest.method == method
    initialRequest.url == url.toString()
    initialRequest.body.bytes == requestBody.bytes
    headers.each {
      assert initialRequest.headers[it.key] == [it.value]
    }

    redirectRequest.method == 'GET'
    redirectRequest.url.toString().endsWith('/json')
    redirectRequest.body == null

    def (redirectResponse, finalResponse) = ctx.responses
    redirectResponse.status == 302
    redirectResponse.body == null
    redirectResponse.headers['Location'][0].endsWith('/json')

    finalResponse.status == 200
    finalResponse.body.bytes == responseBody.bytes

    where:
    endpoint    | method | contentType        | headers                                        | requestBody            | responseBody
    '/redirect' | 'POST' | 'application/json' | ['X-AppSec-Test': 'true', 'Location': '/json'] | '{"hello": "world!" }' | '{"goodbye": "world!"}'
  }

  // parent span must be cast otherwise it breaks debugging classloading (junit loads it early)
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
    def expectedQuery = tagQueryString ? uri.query : null
    def expectedUrl = URIUtils.buildURL(uri.scheme, uri.host, uri.port, uri.path)
    if (expectedQuery != null && !expectedQuery.empty) {
      expectedUrl = "$expectedUrl?$expectedQuery"
    }
    if (otelSemantics && emitsUrlFragment() && uri.rawFragment != null) {
      expectedUrl = "$expectedUrl#$uri.rawFragment"
    }
    trace.span {
      if (parentSpan == null) {
        parent()
      } else {
        childOf((DDSpan) parentSpan)
      }
      if (renameService) {
        serviceName uri.host
      }
      operationName operation()
      resourceName otelSemantics ? OtelHttpSemantics.spanNameMethod(method) : "$method $uri.path"
      spanType DDSpanTypes.HTTP_CLIENT
      errored otelSemantics && status != null && status >= 400 ? true : error
      measured true
      tags {
        "$Tags.COMPONENT" component
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
        "$Tags.PEER_HOSTNAME" {
          it == uri.host || ignorePeer
        }
        "$Tags.PEER_HOST_IPV4" {
          it == null || it == "127.0.0.1" || ignorePeer
        } // Optional
        "$Tags.PEER_PORT" {
          otelSemantics
          ? it == OtelHttpSemantics.serverPort(uri)
          : (it == null || it == uri.port || it == proxy.port || it == 443 || ignorePeer)
        }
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
          "$DDTags.HTTP_FRAGMENT" {
            it == null || it == uri.fragment
          } // Optional
        }
        if (this.isDataStreamsEnabled() && this.expectsPathwayHash()) {
          "$DDTags.PATHWAY_HASH" String
        }
        if (exception) {
          this.assertErrorTags(it, exception)
        } else if (otelSemantics && status != null && status >= 400) {
          "$DDTags.ERROR_TYPE" status.toString()
        }
        if (otelSemantics) {
          defaultTagsNoPeerService()
        } else {
          peerServiceFrom(Tags.PEER_HOSTNAME)
          defaultTags()
        }
        if (extraTags) {
          it.addTags(extraTags)
        }
      }
    }
  }

  void assertErrorTags(TagsAssert tagsAssert, Throwable exception) {
    tagsAssert.errorTags(exception.class, exception.message)
  }

  int size(int size) {
    size
  }

  boolean testRedirects() {
    true
  }

  boolean testCircularRedirects() {
    true
  }

  boolean testConnectionFailure() {
    true
  }

  /**
   * Uses a local self-signed cert, so the client must be configured to ignore cert errors.
   */
  boolean testSecure() {
    false
  }

  /**
   * Client must be configured to use proxy iff url fragment is "proxy".
   */
  boolean testProxy() {
    false
  }

  boolean testRemoteConnection() {
    true
  }

  boolean testCallbackWithParent() {
    // FIXME: this hack is here because callback with parent is broken in play-ws when the stream()
    // function is used.  There is no way to stop a test from a derived class hence the flag
    true
  }

  boolean emitsUrlFragment() {
    true
  }

  boolean testAppSecClientRequest() {
    false
  }

  boolean testAppSecClientRedirect() {
    false
  }

  protected <E> Tuple2<IGCallbacks.Context, E> runUnderAppSecTrace(Closure<E> cl) {
    final ctx = new IGCallbacks.Context()
    final ddctx = new TagContext().withRequestContextDataAppSec(ctx)
    final span = TEST_TRACER.startSpan("test", "test-appsec-span", ddctx)
    try {
      return Tuple.tuple(ctx, AgentTracer.activateSpan(span).withCloseable(cl))
    } finally {
      span.finish()
    }
  }

  static class IGCallbacks {

    static class Context {
      boolean hasAppSecData
      List<HttpClientRequest> requests = []
      List<HttpClientResponse> responses = []
      /** When set, a downstream request whose URL ends with this suffix is blocked. */
      String blockRequestUrlSuffix
    }

    final BiFunction<RequestContext, Long, Flow<Boolean>> httpClientBodySamplingCb = {
      RequestContext rqCtxt, final long requestId ->
      return new Flow.ResultFlow<>(true)
    } as BiFunction<RequestContext, Long, Flow<Boolean>>

    final BiFunction<RequestContext, HttpClientRequest, Flow<Void>> httpClientRequestCb = {
      RequestContext rqCtxt, HttpClientRequest req ->
      final context = rqCtxt.getData(RequestContextSlot.APPSEC) as Context
      final boolean isAppSec = req.headers?.containsKey('X-AppSec-Test')
      if (isAppSec || context?.hasAppSecData) {
        context.hasAppSecData = true
        context.requests.add(req)
      }
      if (context?.blockRequestUrlSuffix != null && req.url?.endsWith(context.blockRequestUrlSuffix)) {
        return blockingFlow()
      }
      Flow.ResultFlow.empty()
    } as BiFunction<RequestContext, HttpClientRequest, Flow<Void>>

    private static Flow<Void> blockingFlow() {
      final action = new Flow.Action.RequestBlockingAction(403, BlockingContentType.AUTO)
      return new Flow<Void>() {
        @Override
        Flow.Action getAction() {
          action
        }

        @Override
        Void getResult() {
          null
        }
      }
    }

    final BiFunction<RequestContext, HttpClientResponse, Flow<Void>> httpClientResponseCb = {
      RequestContext rqCtxt, HttpClientResponse res ->
      final context = rqCtxt.getData(RequestContextSlot.APPSEC) as Context
      if (context?.hasAppSecData) {
        context.responses.add(res)
      }
      Flow.ResultFlow.empty()
    } as BiFunction<RequestContext, HttpClientResponse, Flow<Void>>
  }
}
