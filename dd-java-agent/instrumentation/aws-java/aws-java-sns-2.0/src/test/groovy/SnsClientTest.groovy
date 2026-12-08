import datadog.environment.OperatingSystem
import spock.lang.IgnoreIf

import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.config.GeneralConfig
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.core.datastreams.StatsGroup
import datadog.trace.instrumentation.aws.ExpectedQueryParams
import groovy.json.JsonSlurper
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sns.SnsClient
import software.amazon.awssdk.services.sns.model.PublishResponse
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.QueueAttributeName
import spock.lang.Shared
import spock.util.concurrent.PollingConditions

import java.time.Duration

import static datadog.trace.agent.test.utils.TraceUtils.basicSpan

@IgnoreIf(reason = "Requires a Docker environment capable of running Linux Testcontainers", inherited = true, value = {
  OperatingSystem.isWindows()
})
abstract class SnsClientTest extends VersionedNamingTestBase {
  static final LOCALSTACK = new GenericContainer(DockerImageName.parse(System.getProperty("test.localstack.image")))
  .withExposedPorts(4566) // Default LocalStack port
  .withEnv("SERVICES", "sns,sqs") // Enable SNS and SQS service
  .withReuse(true)
  .withStartupTimeout(Duration.ofSeconds(120))

  @Shared SnsClient snsClient
  @Shared SqsClient sqsClient

  @Shared String testQueueURL
  @Shared String testQueueARN
  @Shared String testTopicARN

  def setupSpec() {
    LOCALSTACK.start()
    def endPoint = "http://" + LOCALSTACK.getHost() + ":" + LOCALSTACK.getMappedPort(4566)
    snsClient = SnsClient.builder()
      .endpointOverride(URI.create(endPoint))
      .region(Region.of("us-east-1"))
      .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
      .build()
    sqsClient = SqsClient.builder()
      .endpointOverride(URI.create(endPoint))
      .region(Region.of("us-east-1"))
      .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
      .build()
    testQueueURL = sqsClient.createQueue {  it.queueName("testqueue") }.queueUrl()
    testQueueARN = sqsClient.getQueueAttributes {it.queueUrl(testQueueURL).attributeNames(QueueAttributeName.QUEUE_ARN)}.attributes().get(QueueAttributeName.QUEUE_ARN)
    testTopicARN = snsClient.createTopic { it.name("testtopic") }.topicArn()
    snsClient.subscribe {it.topicArn(testTopicARN).protocol("sqs").endpoint(testQueueARN)}
  }

  def cleanupSpec() {
    LOCALSTACK.stop()
  }

  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    // Set a service name that gets sorted early with SORT_BY_NAMES
    injectSysConfig(GeneralConfig.SERVICE_NAME, "A-service")
    injectSysConfig(GeneralConfig.DATA_STREAMS_ENABLED, isDataStreamsEnabled().toString())
    injectSysConfig('dd.trace.propagation.style', 'datadog,b3single,b3multi,xray,tracecontext')
  }

  @Override
  String operation() {
    null
  }

  @Override
  String service() {
    null
  }

  abstract String expectedOperation(String awsService, String awsOperation)
  abstract String expectedService(String awsService, String awsOperation)

  def "trace details propagated via SNS system message attributes"() {
    when:
    TEST_WRITER.clear()
    PublishResponse response
    TraceUtils.runUnderTrace('parent', {
      response = snsClient.publish { it.message("sometext").topicArn(testTopicARN)}
    })

    def message = sqsClient.receiveMessage {it.queueUrl(testQueueURL).waitTimeSeconds(3)}.messages().get(0)
    def jsonSlurper = new JsonSlurper()
    def messageBody = jsonSlurper.parseText(message.body())
    def endPoint = "http://" + LOCALSTACK.getHost() + ":" + LOCALSTACK.getMappedPort(4566)

    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }
    then:
    def sendSpan
    assertTraces(1) {
      trace(2) {
        basicSpan(it, "parent")
        span {
          serviceName expectedService("SNS", "Publish")
          operationName expectedOperation("SNS", "Publish")
          resourceName "Sns.Publish"
          spanType DDSpanTypes.HTTP_CLIENT
          errored false
          measured true
          childOf(span(0))
          tags {
            "$Tags.COMPONENT" "java-aws-sdk"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            "$Tags.HTTP_METHOD" "POST"
            "$Tags.HTTP_STATUS" 200
            "$Tags.PEER_PORT" LOCALSTACK.getMappedPort(4566)
            "$Tags.PEER_HOSTNAME" LOCALSTACK.getHost()
            "aws.service" "Sns"
            "aws_service" "Sns"
            "aws.operation" "Publish"
            "aws.agent" "java-aws-sdk"
            "aws.topic.name" "testtopic"
            "topicname" "testtopic"
            "aws.topic.arn" testTopicARN
            "aws.requestId" response.responseMetadata().requestId()
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            urlTags("${endPoint}/", ExpectedQueryParams.getExpectedQueryParams("Publish"))
            defaultTags()
          }
        }
        sendSpan = span(1)
      }
    }

    and:

    if (isDataStreamsEnabled()) {
      StatsGroup first = TEST_DATA_STREAMS_WRITER.groups.find { it.parentHash == 0 }

      verifyAll(first) {
        tags.hasAllTags("direction:out", "topic:testtopic", "type:sns")
      }
    }

    messageBody["Message"] == "sometext"
    String base64EncodedString = messageBody["MessageAttributes"]["_datadog"]["Value"]
    byte[] decodedBytes = base64EncodedString.decodeBase64()
    String decodedString = new String(decodedBytes, "UTF-8")
    JsonSlurper slurper = new JsonSlurper()
    Map traceContextInJson = slurper.parseText(decodedString)
    traceContextInJson['x-datadog-trace-id'] == sendSpan.traceId.toString()
    traceContextInJson['x-datadog-parent-id'] == sendSpan.spanId.toString()
    traceContextInJson['x-datadog-sampling-priority'] == "1"
    !traceContextInJson['dd-pathway-ctx-base64'].toString().isBlank()
  }

  def "datadog context is not injected when SnsInjectDatadogAttribute is disabled"() {
    setup:
    TEST_WRITER.clear()
    injectSysConfig("sns.inject.datadog.attribute.enabled", "false")

    when:
    snsClient.publish { it.message("sometext").topicArn(testTopicARN)}

    def message = sqsClient.receiveMessage { it.queueUrl(testQueueURL).waitTimeSeconds(3) }.messages().get(0)
    def jsonSlurper = new JsonSlurper()
    def messageBody = jsonSlurper.parseText(message.body())
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }
    then:
    assert messageBody["Message"] == "sometext"
    assert  messageBody["MessageAttributes"] == null
  }

  def "publishes to mobile platform endpoints share the platform application's DSM topic"() {
    setup:
    def appArn = snsClient.createPlatformApplication {
      it.name("test-mobile-app").platform("GCM").attributes(["PlatformCredential": "test-key"])
    }.platformApplicationArn()
    def endpointArns = (1..3).collect { idx ->
      snsClient.createPlatformEndpoint { it.platformApplicationArn(appArn).token("device-token-" + idx) }.endpointArn()
    }
    TEST_WRITER.clear()
    TEST_DATA_STREAMS_WRITER.clear()

    when:
    endpointArns.each { arn ->
      snsClient.publish {
        it.message("sometext").targetArn(arn)
      }
    }
    TEST_WRITER.waitForTraces(3)

    then:
    endpointArns.every { it.contains("endpoint/GCM/test-mobile-app/") }
    def publishSpans = TEST_WRITER.flatten().findAll { it.getTag("aws.operation") == "Publish" }
    publishSpans.size() == 3
    // span tags keep the endpoint resource; only the DSM topic uses the application
    publishSpans*.getTag("aws.topic.name").toSet() == endpointArns.collect { it.substring(it.lastIndexOf(':') + 1) }.toSet()
    if (isDataStreamsEnabled()) {
      new PollingConditions(timeout: 3).eventually {
        List<StatsGroup> roots = TEST_DATA_STREAMS_WRITER.groups.findAll { it.parentHash == 0 }
        // at least one point per publish: SnsInterceptor and AwsSdkClientDecorator both record SDK v2 publishes
        assert roots.sum { it.pathwayLatency.count } >= 3
        assert TEST_DATA_STREAMS_WRITER.groups.every { it.tags.hasAllTags("direction:out", "topic:test-mobile-app", "type:sns") }
        // one edge for the application, not one per device endpoint
        assert roots*.hash.toSet().size() == 1
      }
    }
  }

  def "SNS message to phone number doesn't leak exception"() {
    when:
    snsClient.publish { it.message("sometext").phoneNumber("+19995550123") }

    then:
    noExceptionThrown()
  }

  def "test propagation styles"() {
    when:
    TEST_WRITER.clear()
    snsClient.publish { req ->
      req.message("test message")
        .topicArn(testTopicARN)
    }

    def message = sqsClient.receiveMessage { it.queueUrl(testQueueURL).waitTimeSeconds(3) }.messages().get(0)
    def messageBody = new JsonSlurper().parseText(message.body())

    String base64EncodedString = messageBody["MessageAttributes"]["_datadog"]["Value"]
    byte[] decodedBytes = base64EncodedString.decodeBase64()
    String decodedString = new String(decodedBytes, "UTF-8")
    def traceContext = new JsonSlurper().parseText(decodedString)

    then:
    expectedHeaders.each { header ->
      assert traceContext[header] != null, "Header $header is missing"
    }

    where:
    expectedHeaders = [
      'x-datadog-trace-id',
      'x-datadog-parent-id',
      'x-datadog-sampling-priority',
      'b3',
      'X-B3-TraceId',
      'X-B3-SpanId',
      'X-Amzn-Trace-Id',
      'traceparent',
      'tracestate'
    ]
  }
}

class SnsClientV0Test extends SnsClientTest {

  @Override
  String expectedOperation(String awsService, String awsOperation) {
    if ("SNS" == awsService) {
      return "aws.http"
    }
    return "http.request"
  }

  @Override
  String expectedService(String awsService, String awsOperation) {
    if ("SNS" == awsService) {
      return "sns"
    }
    return "A-service"
  }

  @Override
  int version() {
    0
  }
}

class SnsClientV1ForkedTest extends SnsClientTest {

  @Override
  String expectedOperation(String awsService, String awsOperation) {
    if (awsService == "SNS" && awsOperation == "Publish") {
      return "aws.sns.send"
    }
    return "http.client.request"
  }

  @Override
  String expectedService(String awsService, String awsOperation) {
    "A-service"
  }

  @Override
  int version() {
    1
  }
}

class SnsClientV0DataStreamsTest extends SnsClientTest {

  @Override
  String expectedOperation(String awsService, String awsOperation) {
    if ("SNS" == awsService) {
      return "aws.http"
    }
    return "http.request"
  }

  @Override
  String expectedService(String awsService, String awsOperation) {
    if ("SNS" == awsService) {
      return "sns"
    }
    return "A-service"
  }
  @Override
  boolean isDataStreamsEnabled() {
    true
  }
  @Override
  int version() {
    0
  }
}
class SnsClientV1DataStreamsForkedTest extends SnsClientTest {

  @Override
  String expectedOperation(String awsService, String awsOperation) {
    if (awsService == "SNS" && awsOperation == "Publish") {
      return "aws.sns.send"
    }
    return "http.client.request"
  }

  @Override
  String expectedService(String awsService, String awsOperation) {
    "A-service"
  }
  @Override
  boolean isDataStreamsEnabled() {
    true
  }
  @Override
  int version() {
    1
  }
}
