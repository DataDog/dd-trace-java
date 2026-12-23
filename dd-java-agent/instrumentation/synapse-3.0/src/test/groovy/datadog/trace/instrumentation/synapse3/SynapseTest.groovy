package datadog.trace.instrumentation.synapse3


import datadog.trace.agent.test.asserts.TraceAssert
import datadog.trace.agent.test.naming.TestingGenericHttpNamingConventions
import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.agent.test.utils.OkHttpUtils
import datadog.trace.agent.test.utils.PortUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.config.GeneralConfig
import datadog.trace.api.env.CapturedEnvironment
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.core.DDSpan
import datadog.trace.test.util.Flaky
import groovy.text.GStringTemplateEngine
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.apache.axis2.description.TransportInDescription
import org.apache.axis2.transport.TransportListener
import org.apache.http.impl.nio.reactor.DefaultListeningIOReactor
import org.apache.http.nio.reactor.ListenerEndpoint
import org.apache.synapse.ServerConfigurationInformation
import org.apache.synapse.ServerContextInformation
import org.apache.synapse.ServerManager
import org.apache.synapse.transport.passthru.PassThroughHttpListener
import spock.lang.Shared

import java.lang.reflect.Field
import java.util.concurrent.TimeUnit

@Flaky("Occasionally times out when receiving traces")
abstract class SynapseTest extends VersionedNamingTestBase {

  String expectedServiceName() {
    CapturedEnvironment.get().getProperties().get(GeneralConfig.SERVICE_NAME)
  }

  @Shared
  ServerManager server

  @Shared
  OkHttpClient client

  @Shared
  int port

  def setupSpec() {
    def synapseHome = new File(getClass().getResource('/synapse').toURI())
    ServerConfigurationInformation config = new ServerConfigurationInformation()

    config.setSynapseHome(synapseHome.absolutePath)
    config.setAxis2RepoLocation(new File(synapseHome, 'repository').absolutePath)
    config.setSynapseXMLLocation(new File(synapseHome, 'repository/conf/synapse.xml').absolutePath)
    config.setAxis2Xml(new File(synapseHome, 'repository/conf/axis2.xml').absolutePath)

    server = new ServerManager()
    server.init(config, new ServerContextInformation(config))
    server.start()

    port = getPort(server)
    assert port > 0
    PortUtils.waitForPortToOpen(port, 20, TimeUnit.SECONDS)

    def synapseConfig = server.getServerContextInformation().getSynapseConfiguration()

    def proxyService = synapseConfig.getProxyService('StockQuoteProxy')
    def proxyEndpoint = proxyService.getTargetInLineEndpoint()
    proxyEndpoint.definition.address = new GStringTemplateEngine()
      .createTemplate(proxyEndpoint.definition.address)
      .make([serverPort:port])
    proxyService.start(synapseConfig)

    client = OkHttpUtils.client()
  }

  def getPort(ServerManager server) {
    Map<String, TransportInDescription> trpIns = server.getServerContextInformation().
      getSynapseConfiguration().getAxisConfiguration().getTransportsIn()
    assert trpIns.size() == 1

    TransportListener listener = trpIns.get("http").getReceiver()
    assert listener instanceof PassThroughHttpListener

    Field ioReactorField = PassThroughHttpListener.getDeclaredField("ioReactor")
    ioReactorField.setAccessible(true)
    DefaultListeningIOReactor ioReactor = (DefaultListeningIOReactor)ioReactorField.get(listener)
    Set<ListenerEndpoint> endPoints = ioReactor.getEndpoints()
    assert endPoints.size() == 1

    InetSocketAddress address = (InetSocketAddress)endPoints[0].getAddress()
    return address.getPort()
  }

  abstract String expectedServerOperation()

  def cleanupSpec() {
    server?.shutdown()
  }

  def "test plain request is traced"() {
    setup:
    def query = 'wsdl'
    def request = new Request.Builder()
      .url("http://127.0.0.1:${port}/services/SimpleStockQuoteService?${query}")
      .get()
      .build()

    when:
    int statusCode = client.newCall(request).execute().code()

    then:
    assertTraces(1) {
      trace(1) {
        serverSpan(it, 0, 'GET', statusCode, query)
      }
    }
    statusCode == 200
  }

  def "test plain request is traced with legacy operation name"() {
    setup:
    injectSysConfig("integration.synapse.legacy-operation-name", "true")
    def query = 'wsdl'
    def request = new Request.Builder()
      .url("http://127.0.0.1:${port}/services/SimpleStockQuoteService?${query}")
      .get()
      .build()

    when:
    int statusCode = client.newCall(request).execute().code()

    then:
    assertTraces(1) {
      trace(1) {
        serverSpan(it, 0, 'GET', statusCode, query, null, false, true)
      }
    }
    statusCode == 200
  }

  def "test plain request is traced when the worker exits after the response is written"() {
    setup:
    // the worker serves ?wsdl itself, then waits until the I/O reactor has written the response
    def query = "wsdl&${LateWorkerExitGetProcessor.WORKER_EXITS_LATE}"
    def request = new Request.Builder()
      .url("http://127.0.0.1:${port}/services/SimpleStockQuoteService?${query}")
      .get()
      .build()

    when:
    int statusCode = client.newCall(request).execute().code()

    then:
    assertTraces(1) {
      trace(1) {
        serverSpan(it, 0, 'GET', statusCode, query)
      }
    }
    statusCode == 200
  }

  def "test passthru request is traced"() {
    setup:
    def request = new Request.Builder()
      .url("http://127.0.0.1:${port}/services/SimpleStockQuoteService")
      .header('Content-Type', 'text/xml')
      .header('WSAction', 'urn:getRandomQuote')
      .header('SOAPAction', 'urn:getRandomQuote')
      .post(RequestBody.create(MediaType.get('text/xml'), '''
          <s11:Envelope xmlns:s11='http://schemas.xmlsoap.org/soap/envelope/'>
            <s11:Body/>
          </s11:Envelope>'''))
      .build()

    when:
    int statusCode = client.newCall(request).execute().code()

    then:
    assertTraces(1) {
      trace(1) {
        serverSpan(it, 0, 'POST', statusCode)
      }
    }
    statusCode == 200
  }

  def "test error status is captured"() {
    setup:
    def request = new Request.Builder()
      .url("http://127.0.0.1:${port}/services/SimpleStockQuoteService")
      .header('Content-Type', 'text/xml')
      .header('WSAction', 'urn:getQuoteError')
      .header('SOAPAction', 'urn:getQuoteError')
      .post(RequestBody.create(MediaType.get('text/xml'), '''
          <s11:Envelope xmlns:s11='http://schemas.xmlsoap.org/soap/envelope/'>
            <s11:Body/>
          </s11:Envelope>'''))
      .build()

    when:
    int statusCode = client.newCall(request).execute().code()

    then:
    assertTraces(1) {
      trace(1) {
        serverSpan(it, 0, 'POST', statusCode)
      }
    }
    statusCode == 500
  }

  def "test client request is traced"() {
    setup:
    def request = new Request.Builder()
      .url("http://127.0.0.1:${port}/services/StockQuoteProxy")
      .header('Content-Type', 'text/xml')
      .header('WSAction', 'urn:getRandomQuote')
      .header('SOAPAction', 'urn:getRandomQuote')
      .post(RequestBody.create(MediaType.get('text/xml'), '''
          <s11:Envelope xmlns:s11='http://schemas.xmlsoap.org/soap/envelope/'>
            <s11:Body/>
          </s11:Envelope>'''))
      .build()

    when:
    int statusCode = client.newCall(request).execute().code()

    then:
    assertTraces(2, SORT_TRACES_BY_NAMES) {
      def expectedServerSpanParent = trace(1)[1]
      trace(1) {
        serverSpan(it, 0, 'POST', statusCode, null, expectedServerSpanParent, true)
      }
      trace(2) {
        proxySpan(it, 0, 'POST', statusCode)
        clientSpan(it, 1, 'POST', statusCode, span(0))
        assert span(1).traceId == expectedServerSpanParent.traceId
      }
    }
    statusCode == 200
  }

  def serverSpan(TraceAssert trace, int index, String method, int statusCode, String query = null, Object parentSpan = null, boolean distributedRootSpan = false, boolean legacyOperationName = false) {
    trace.span {
      serviceName expectedServiceName()
      operationName legacyOperationName ? "http.request" : expectedServerOperation()
      resourceName "${method} /services/SimpleStockQuoteService"
      spanType DDSpanTypes.HTTP_SERVER
      errored statusCode >= 500
      if (parentSpan == null) {
        parent()
      } else {
        childOf((DDSpan) parentSpan)
      }
      topLevel parentSpan == null || distributedRootSpan
      tags {
        "$Tags.COMPONENT" "synapse-server"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
        "$Tags.PEER_HOST_IPV4" "127.0.0.1"
        "$Tags.PEER_PORT" Integer
        "$Tags.HTTP_URL" query ? "/services/SimpleStockQuoteService?${query}" : "/services/SimpleStockQuoteService"
        "$DDTags.HTTP_QUERY" query
        "$Tags.HTTP_METHOD" method
        "$Tags.HTTP_STATUS" statusCode
        "$Tags.HTTP_USER_AGENT" String
        "$Tags.HTTP_CLIENT_IP" "127.0.0.1"
        "$Tags.NETWORK_CLIENT_IP" "127.0.0.1"
        defaultTags(distributedRootSpan)
      }
    }
  }

  def proxySpan(TraceAssert trace, int index, String method, int statusCode, Object parentSpan = null) {
    trace.span {
      serviceName expectedServiceName()
      operationName expectedServerOperation()
      resourceName "${method} /services/StockQuoteProxy"
      spanType DDSpanTypes.HTTP_SERVER
      errored statusCode >= 500
      if (parentSpan == null) {
        parent()
      } else {
        childOf((DDSpan) parentSpan)
      }
      topLevel parentSpan == null
      tags {
        "$Tags.COMPONENT" "synapse-server"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_SERVER
        "$Tags.PEER_HOST_IPV4" "127.0.0.1"
        "$Tags.PEER_PORT" Integer
        "$Tags.HTTP_URL" "/services/StockQuoteProxy"
        "$Tags.HTTP_METHOD" method
        "$Tags.HTTP_STATUS" statusCode
        "$Tags.HTTP_USER_AGENT" String
        "$Tags.HTTP_CLIENT_IP" "127.0.0.1"
        "$Tags.NETWORK_CLIENT_IP" "127.0.0.1"
        defaultTags()
      }
    }
  }

  def clientSpan(TraceAssert trace, int index, String method, int statusCode, Object parentSpan = null) {
    trace.span {
      serviceName expectedServiceName()
      operationName operation()
      resourceName "${method} /services/SimpleStockQuoteService"
      spanType DDSpanTypes.HTTP_CLIENT
      errored statusCode >= 500
      if (parentSpan == null) {
        parent()
      } else {
        childOf((DDSpan) parentSpan)
      }
      topLevel parentSpan == null
      tags {
        "$Tags.COMPONENT" "synapse-client"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
        "$Tags.PEER_HOSTNAME" String
        "$Tags.PEER_HOST_IPV4" "127.0.0.1"
        "$Tags.PEER_PORT" Integer
        "$Tags.HTTP_URL" "/services/SimpleStockQuoteService"
        "$Tags.HTTP_METHOD" method
        "$Tags.HTTP_STATUS" statusCode
        defaultTags()
      }
    }
  }
}

class SynapseV0ForkedTest extends SynapseTest implements TestingGenericHttpNamingConventions.ClientV0 {


  @Override
  String expectedServerOperation() {
    return "synapse.request"
  }
}

class SynapseV1ForkedTest extends SynapseTest implements TestingGenericHttpNamingConventions.ClientV1 {

  @Override
  String expectedServerOperation() {
    return "http.server.request"
  }
}
