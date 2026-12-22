package datadog.smoketest

import datadog.trace.agent.test.utils.PortUtils
import datadog.trace.test.agent.decoder.DecodedSpan
import datadog.trace.test.util.ThreadUtils
import okhttp3.Request
import spock.lang.Shared
import spock.util.concurrent.PollingConditions

import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

abstract class QuarkusNativeSmokeTest extends AbstractServerSmokeTest {

  // Only set when running the executable, never when building it
  private static final String EXTERNAL_ENV = 'it-false,cn-quarkus-native,pu-smoke-test'

  // Enable trace payload decoding so tests can assert on span tags (e.g. _dd.base_service),
  // not just trace shape.
  @Override
  Closure decodedTracesCallback() {
    return { trace -> true }
  }

  @Override
  protected String skipScopeContinuationCheckReason() {
    'Native images cannot load the JVM diagnostic companion agent or retransform tracer classes.'
  }

  @Override
  ProcessBuilder createProcessBuilder() {
    String quarkusNativeExecutable = System.getProperty('datadog.smoketest.quarkus.native.executable')

    List<String> command = new ArrayList<>()
    command.add(quarkusNativeExecutable)
    command.addAll(nativeJavaProperties)
    command.addAll((String[]) [
      "-Ddd.writer.type=MultiWriter:TraceStructureWriter:${output.getAbsolutePath()},DDAgentWriter",
      "-Ddd.app.customlogmanager=true",
      "-Dquarkus.http.port=${httpPort}"
    ])
    command.addAll(additionalArguments())
    ProcessBuilder processBuilder = new ProcessBuilder(command)
    processBuilder.environment().put('DD_EXTERNAL_ENV', EXTERNAL_ENV)
    processBuilder.directory(new File(buildDirectory))
  }

  protected List<String> additionalArguments() {
    return Collections.emptyList()
  }

  @Override
  File createTemporaryFile() {
    return new File("${buildDirectory}/tmp/trace-structure-quarkus-native.out")
  }

  @Override
  protected Set<String> expectedTraces() {
    ['[netty.request[vertx.route-handler[jakarta-rs.request]]]'] as Set
  }

  @Shared
  int totalInvocations = 100

  @Shared
  String endpointName = helloEndpointName()

  abstract String helloEndpointName()

  abstract String resourceName()

  @Override
  boolean testTelemetry() {
    return false
  }

  def "get welcome endpoint in parallel"() {
    expect:
    // Do one request before to initialize the server
    doAndValidateRequest(1)
    ThreadUtils.runConcurrently(10, totalInvocations - 1, {
      def id = ThreadLocalRandom.current().nextInt(1, 4711)
      doAndValidateRequest(id)
    })
    waitForTraceCount(totalInvocations) == totalInvocations
    validateLogInjection(resourceName()) == totalInvocations
  }

  def "resolved service does not spuriously tag _dd.base_service"() {
    setup:
    def poll = new PollingConditions(timeout: 30)

    expect:
    // Guards against APMS-20492: on a GraalVM/Mandrel native-image build, the resolved
    // service could get frozen at build time with the native-image builder's own process
    // identity, causing every span to carry a spurious _dd.base_service because it no
    // longer matches the real DD_SERVICE the app is run with. Every span in the trace
    // (not just one) must have the correct service and no _dd.base_service tag.
    doAndValidateRequest(1)
    waitForTrace(poll) { trace ->
      trace.spans.every { DecodedSpan span ->
        span.service == SERVICE_NAME && !span.meta.containsKey('_dd.base_service')
      }
    }
  }

  def "origin detection uses the environment of the running application"() {
    expect:
    // Guards against APMS-21333: ContainerInfo reads the container ID, entity ID and external env
    // in its static initializer, which must not run while the image is being built.
    doAndValidateRequest(1)
    waitForTraceCount(1) >= 1
    lastTraceRequestHeaders.get('Datadog-External-Env') == EXTERNAL_ENV
  }

  def "process tags describe the running application"() {
    expect:
    // svc.auto is only present when the service name was not configured, as in the image builder
    doAndValidateRequest(1)
    waitForSpan(defaultPoll) { DecodedSpan span ->
      def processTags = span.meta.get('_dd.tags.process')
      processTags?.contains('svc.user:true') && !processTags.contains('svc.auto:')
    }
  }

  def "each process has its own runtime id"() {
    setup:
    int secondPort = PortUtils.randomOpenPort()
    List<String> command = [System.getProperty('datadog.smoketest.quarkus.native.executable')]
    command.addAll(nativeJavaProperties)
    command.add("-Dquarkus.http.port=${secondPort}".toString())
    def second = new ProcessBuilder(command)
      .directory(new File(buildDirectory))
      .redirectErrorStream(true)
      .redirectOutput(new File(buildDirectory, "reports/second-${getClass().simpleName}.log"))
      .start()
    PortUtils.waitForPortToOpen(secondPort, 30, TimeUnit.SECONDS, second)

    when:
    doAndValidateRequest(1)
    doAndValidateRequest(2, secondPort)

    then:
    defaultPoll.eventually {
      def runtimeIds = decodeTraces.collectMany { it.spans }
      .collect { it.meta.get('runtime-id') }
      .findAll { it != null } as Set
      assert runtimeIds.size() == 2
    }

    cleanup:
    second?.destroy()
    if (second != null && !second.waitFor(10, TimeUnit.SECONDS)) {
      second.destroyForcibly()
    }
  }

  void doAndValidateRequest(int id, int port = httpPort) {
    String url = "http://localhost:$port/$endpointName?id=$id"
    def request = new Request.Builder().url(url).get().build()
    def response = client.newCall(request).execute()
    def responseBodyStr = response.body().string()
    assert responseBodyStr == "Hello $id!"
    assert response.code() == 200
  }

  int validateLogInjection(String resourceName) {
    BufferedReader reader = new BufferedReader(new FileReader(new File(logFilePath)))
    int lines = 0
    try {
      String line = reader.readLine()
      while (null != line) {
        if (line.contains(resourceName)) {
          lines++
          def parts = line.split(Pattern.quote("|"))
          def mdcTraceId = parts[2]
          def mdcSpanId = parts[4]
          def tracerTraceId = parts[6]
          def tracerSpanId = parts[8]
          assert tracerTraceId != ""
          assert mdcTraceId == tracerTraceId
          assert tracerSpanId != ""
          assert mdcSpanId == tracerSpanId
        }
        line = reader.readLine()
      }
    } finally {
      reader.close()
    }
    return lines
  }
}
