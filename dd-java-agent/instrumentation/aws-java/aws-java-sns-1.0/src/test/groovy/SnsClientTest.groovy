import datadog.environment.OperatingSystem
import spock.lang.IgnoreIf

import com.amazonaws.auth.AWSStaticCredentialsProvider
import com.amazonaws.auth.BasicAWSCredentials
import com.amazonaws.client.builder.AwsClientBuilder
import com.amazonaws.services.sns.AmazonSNSClient
import com.amazonaws.services.sns.AmazonSNSClientBuilder
import com.amazonaws.services.sns.model.CreatePlatformApplicationRequest
import com.amazonaws.services.sns.model.CreatePlatformEndpointRequest
import com.amazonaws.services.sns.model.MessageAttributeValue
import com.amazonaws.services.sns.model.PublishRequest
import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.config.GeneralConfig
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.core.datastreams.StatsGroup
import groovy.json.JsonSlurper
import java.time.Duration
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.QueueAttributeName
import spock.lang.Shared
import spock.util.concurrent.PollingConditions

@IgnoreIf(reason = "Requires a Docker environment capable of running Linux Testcontainers", inherited = true, value = {
  OperatingSystem.isWindows()
})
abstract class SnsClientTest extends VersionedNamingTestBase {

  static final LOCALSTACK = new GenericContainer(DockerImageName.parse(System.getProperty("test.localstack.image")))
  .withExposedPorts(4566) // Default LocalStack port
  .withEnv("SERVICES", "sns,sqs") // Enable SNS and SQS service
  .withReuse(true)
  .withStartupTimeout(Duration.ofSeconds(120))

  @Shared AmazonSNSClient snsClient
  @Shared SqsClient sqsClient

  @Shared String testQueueURL
  @Shared String testQueueARN
  @Shared String testTopicARN


  def setupSpec() {
    LOCALSTACK.start()
    def endPoint = "http://" + LOCALSTACK.getHost() + ":" + LOCALSTACK.getMappedPort(4566)
    snsClient = AmazonSNSClientBuilder.standard()
      .withEndpointConfiguration(new AwsClientBuilder.EndpointConfiguration(endPoint, "us-east-1"))
      .withCredentials( new AWSStaticCredentialsProvider(new BasicAWSCredentials("test", "test")))
      .build()
    sqsClient = SqsClient.builder()
      .endpointOverride(URI.create(endPoint))
      .region(Region.of("us-east-1"))
      .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
      .build()
    testQueueURL = sqsClient.createQueue {  it.queueName("testqueue") }.queueUrl()
    testQueueARN = sqsClient.getQueueAttributes {it.queueUrl(testQueueURL).attributeNames(QueueAttributeName.QUEUE_ARN)}.attributes().get(QueueAttributeName.QUEUE_ARN)
    testTopicARN = snsClient.createTopic("testtopic").topicArn
    snsClient.subscribe(testTopicARN, "sqs", testQueueARN)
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

  def "trace details propagated when message attributes are readonly"() {
    when:
    TEST_WRITER.clear()

    def headers = new HashMap<String, MessageAttributeValue>()
    headers.put("mykey", new MessageAttributeValue().withStringValue("myvalue").withDataType("String"))
    def readonlyHeaders = Collections.unmodifiableMap(headers)
    snsClient.publish(new PublishRequest().withMessage("sometext").withTopicArn(testTopicARN).withMessageAttributes(readonlyHeaders))

    def message = sqsClient.receiveMessage { it.queueUrl(testQueueURL).waitTimeSeconds(3) }.messages().get(0)

    def messageBody = new JsonSlurper().parseText(message.body())

    then:
    // injected value is here
    String injectedValue = messageBody["MessageAttributes"]["_datadog"]["Value"]
    injectedValue.length() > 0
    // original header value is still present
    messageBody["MessageAttributes"]["mykey"] != null
  }

  def "trace details propagated via SNS system message attributes"() {
    when:
    TEST_WRITER.clear()
    TraceUtils.runUnderTrace('parent', {
      snsClient.publish(testTopicARN, 'sometext')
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
    assertTraces(2) {
      trace(2) {
        span(0) {
          hasServiceName()
          operationName "parent"
          resourceName "parent"
          errored false
          tags {
            // The SNS publish span carries the pathway hash.
            defaultTags()
          }
        }

        span(1) {
          serviceName expectedService("SNS", "Publish")
          operationName expectedOperation("SNS", "Publish")
          resourceName "SNS.Publish"
          spanType DDSpanTypes.HTTP_CLIENT
          errored false
          measured true
          childOf(span(0))
          tags {
            "$Tags.COMPONENT" "java-aws-sdk"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            "$Tags.HTTP_URL" endPoint+'/'
            "$Tags.HTTP_METHOD" "POST"
            "$Tags.HTTP_STATUS" 200
            "$Tags.PEER_PORT" LOCALSTACK.getMappedPort(4566)
            "$Tags.PEER_HOSTNAME" LOCALSTACK.getHost()
            "aws.service" "AmazonSNS"
            "aws_service" "sns"
            "aws.endpoint" endPoint
            "aws.operation" "PublishRequest"
            "aws.agent" "java-aws-sdk"
            "aws.topic.name" "testtopic"
            "topicname" "testtopic"
            "aws.topic.arn" testTopicARN
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            defaultTags()
          }
        }
        sendSpan = span(1)
      }
      trace(1) {
        span {
          serviceName expectedService("None", "http.post")
          operationName expectedOperation("None", "http.post")
          resourceName "POST /"
          spanType DDSpanTypes.HTTP_CLIENT
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "apache-httpclient"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            "$Tags.HTTP_URL" endPoint+'/'
            "$Tags.HTTP_METHOD" "POST"
            "$Tags.HTTP_STATUS" 200
            "$Tags.PEER_PORT" LOCALSTACK.getMappedPort(4566)
            "$Tags.PEER_HOSTNAME" LOCALSTACK.getHost()
            defaultTags(true)
          }
        }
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
    snsClient.publish(testTopicARN, 'sometext')

    def message = sqsClient.receiveMessage { it.queueUrl(testQueueURL).waitTimeSeconds(3) }.messages().get(0)
    def jsonSlurper = new JsonSlurper()
    def messageBody = jsonSlurper.parseText(message.body())
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(1)
    }
    then:
    assert messageBody["Message"] == "sometext"
    assert messageBody["MessageAttributes"] == null
  }

  def "publishes to mobile platform endpoints share the platform application's DSM topic"() {
    setup:
    def appArn = snsClient.createPlatformApplication(new CreatePlatformApplicationRequest()
      .withName("test-mobile-app").withPlatform("GCM").withAttributes(["PlatformCredential": "test-key"])).platformApplicationArn
    def endpointArns = (1..3).collect { idx ->
      snsClient.createPlatformEndpoint(new CreatePlatformEndpointRequest()
        .withPlatformApplicationArn(appArn).withToken("device-token-" + idx)).endpointArn
    }
    TEST_WRITER.clear()
    TEST_DATA_STREAMS_WRITER.clear()

    when:
    endpointArns.each { arn -> snsClient.publish(new PublishRequest().withMessage("sometext").withTargetArn(arn)) }
    TEST_WRITER.waitForTraces(3)

    then:
    endpointArns.every { it.contains("endpoint/GCM/test-mobile-app/") }
    if (isDataStreamsEnabled()) {
      new PollingConditions(timeout: 3).eventually {
        List<StatsGroup> roots = TEST_DATA_STREAMS_WRITER.groups.findAll { it.parentHash == 0 }
        assert roots.sum { it.pathwayLatency.count } == 3
        assert TEST_DATA_STREAMS_WRITER.groups.every { it.tags.hasAllTags("direction:out", "topic:test-mobile-app", "type:sns") }
        // one edge for the application, not one per device endpoint
        assert roots*.hash.toSet().size() == 1
      }
    }
  }

  def "SNS message to phone number doesn't leak exception"() {
    when:
    snsClient.publish(new PublishRequest().withPhoneNumber("+19995550123").withMessage('sometext'))

    then:
    noExceptionThrown()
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
