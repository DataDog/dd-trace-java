import datadog.trace.agent.test.base.HttpServer
import datadog.trace.agent.test.base.HttpServerTest
import datadog.trace.instrumentation.pekkohttp.PekkoHttpServerDecorator

abstract class AbstractPekkoHttp2ServerInstrumentationTest extends HttpServerTest<PekkoHttp2TestWebServer> {

  @Override
  String component() {
    return PekkoHttpServerDecorator.DECORATE.component()
  }

  @Override
  String expectedOperationName() {
    return "pekko-http.request"
  }

  @Override
  boolean testExceptionBody() {
    false
  }

  @Override
  boolean hasPeerInformation() {
    return false
  }

  @Override
  boolean hasExtraErrorInformation() {
    return true
  }

  @Override
  boolean changesAll404s() {
    true
  }

  @Override
  boolean testBadUrl() {
    false
  }
}

class PekkoHttp2ServerInstrumentationBindFlowTest extends AbstractPekkoHttp2ServerInstrumentationTest {
  @Override
  HttpServer server() {
    return new PekkoHttp2TestWebServer(PekkoHttp2TestWebServer.ServerBuilderBindFlow())
  }

  @Override
  boolean redirectHasBody() {
    return true
  }
}

class PekkoHttp2ServerInstrumentationBindTest extends AbstractPekkoHttp2ServerInstrumentationTest {
  @Override
  HttpServer server() {
    return new PekkoHttp2TestWebServer(PekkoHttp2TestWebServer.ServerBuilderBind())
  }
}

class PekkoHttp2ServerInstrumentationBindSyncTest extends AbstractPekkoHttp2ServerInstrumentationTest {
  @Override
  HttpServer server() {
    return new PekkoHttp2TestWebServer(PekkoHttp2TestWebServer.ServerBuilderBindSync())
  }
}

class PekkoHttp2ServerInstrumentationBindAsyncHttp2Test extends AbstractPekkoHttp2ServerInstrumentationTest {
  @Override
  HttpServer server() {
    return new PekkoHttp2TestWebServer(PekkoHttp2TestWebServer.ServerBuilderBindHttp2())
  }
}
