import static datadog.trace.agent.test.utils.TraceUtils.basicSpan

import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.agent.test.asserts.TraceAssert
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.config.GeneralConfig
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.core.DDSpan
import datadog.trace.instrumentation.aws.ExpectedQueryParams
import io.awspring.cloud.sqs.operations.SqsTemplate
import listener.Config
import listener.TestListener
import org.elasticmq.rest.sqs.SQSRestServer
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.messaging.support.GenericMessage
import software.amazon.awssdk.services.sqs.SqsAsyncClient


class SpringListenerSQSTest extends InstrumentationSpecification {
  // The AWS SDK pulled by spring-cloud-aws 4 uses the SQS JSON protocol: requests carry no query string,
  // and the elasticmq version that supports it does not return the fixed request ID
  static final boolean SQS_JSON_PROTOCOL = Boolean.getBoolean('test.dd.latestDepTest')
  static final Object REQUEST_ID = SQS_JSON_PROTOCOL ? { it != null } : "00000000-0000-0000-0000-000000000000"

  static List<String> expectedQueryParams(String operation) {
    return SQS_JSON_PROTOCOL ? [] : ExpectedQueryParams.getExpectedQueryParams(operation)
  }


  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(GeneralConfig.SERVICE_NAME, "my-service")
  }

  def "receiving message context used when no immediate context"() {
    setup:
    def context = new AnnotationConfigApplicationContext(Config)
    def address = context.getBean(SQSRestServer).waitUntilStarted().localAddress()
    def template = SqsTemplate.newTemplate(context.getBean(SqsAsyncClient))
    TEST_WRITER.waitForTraces(2)
    TEST_WRITER.clear()

    when:
    TraceUtils.runUnderTrace("parent") {
      template.sendAsync("SpringListenerSQS", "a message").get()
    }

    then:
    def sendingSpan
    assertTraces(4, SORT_TRACES_BY_START) {
      sortSpansByStart()
      trace(3) {
        basicSpan(it, "parent")
        getQueueUrl(it, address, span(0))
        sendMessage(it, address, span(0))
        sendingSpan = span(2)
      }
      trace(1) {
        receiveMessage(it, address, sendingSpan)
      }
      trace(1) {
        springSqsListener(it, sendingSpan)
      }
      trace(1) {
        deleteMessageBatch(it, address)
      }
    }
  }

  def "embedded _datadog context used when no immediate context"() {
    setup:
    def context = new AnnotationConfigApplicationContext(Config)
    def address = context.getBean(SQSRestServer).waitUntilStarted().localAddress()
    def template = SqsTemplate.newTemplate(context.getBean(SqsAsyncClient))
    TEST_WRITER.waitForTraces(2)
    TEST_WRITER.clear()

    when:
    def message = new GenericMessage("a message", [
      '_datadog' : "{\"x-datadog-trace-id\": \"4948377316357291421\", \"x-datadog-parent-id\": \"6746998015037429512\", \"x-datadog-sampling-priority\": \"1\"}"
    ])
    TraceUtils.runUnderTrace("parent") {
      template.sendAsync("SpringListenerSQS", message).get()
    }

    then:
    assertTraces(4, SORT_TRACES_BY_START) {
      sortSpansByStart()
      trace(3) {
        basicSpan(it, "parent")
        getQueueUrl(it, address, span(0))
        sendMessage(it, address, span(0))
      }
      trace(1) {
        span {
          serviceName "sqs"
          operationName "aws.http"
          resourceName "Sqs.ReceiveMessage"
          spanType DDSpanTypes.MESSAGE_CONSUMER
          errored false
          measured true
          traceId(4948377316357291421 as BigInteger)
          parentSpanId(6746998015037429512 as BigInteger)
          tags {
            "$Tags.COMPONENT" "java-aws-sdk"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CONSUMER
            "aws.service" "Sqs"
            "aws_service" "Sqs"
            "aws.operation" "ReceiveMessage"
            "aws.agent" "java-aws-sdk"
            "aws.queue.url" "http://localhost:${address.port}/000000000000/SpringListenerSQS"
            "aws.queue.name" "SpringListenerSQS"
            "aws.requestId" REQUEST_ID
            "queuename" "SpringListenerSQS"
            defaultTags(true)
          }
        }
      }
      trace(1) {
        span {
          serviceName "my-service"
          operationName "spring.consume"
          resourceName "TestListener.observe"
          spanType DDSpanTypes.MESSAGE_CONSUMER
          errored false
          measured true
          traceId(4948377316357291421 as BigInteger)
          parentSpanId(6746998015037429512 as BigInteger)
          tags {
            "$Tags.COMPONENT" "spring-messaging"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CONSUMER
            defaultTags(true)
          }
        }
      }
      trace(1) {
        deleteMessageBatch(it, address)
      }
    }
  }

  def "async handler keeps spring.consume span active during CompletableFuture execution"() {
    setup:
    def context = new AnnotationConfigApplicationContext(Config)
    def listener = context.getBean(TestListener)
    listener.prepareAsyncObservation()
    def address = context.getBean(SQSRestServer).waitUntilStarted().localAddress()
    def template = SqsTemplate.newTemplate(context.getBean(SqsAsyncClient))
    TEST_WRITER.waitForTraces(2)
    TEST_WRITER.clear()

    when:
    TraceUtils.runUnderTrace("parent") {
      template.sendAsync("SpringListenerSQSAsync", "an async message").get()
    }
    listener.awaitAsyncStarted()

    then:
    TEST_WRITER.waitForTraces(2)
    assert TEST_WRITER.size() == 2
    assert listener.activeParentFinished == false

    when:
    listener.releaseAsyncObservation()

    then:
    def sendingSpan
    assertTraces(4, SORT_TRACES_BY_START) {
      sortSpansByStart()
      trace(3) {
        basicSpan(it, "parent")
        getQueueUrl(it, address, span(0), "SpringListenerSQSAsync")
        sendMessage(it, address, span(0), "SpringListenerSQSAsync")
        sendingSpan = span(2)
      }
      trace(1) {
        receiveMessage(it, address, sendingSpan, "SpringListenerSQSAsync")
      }
      trace(2) {
        span {
          serviceName "my-service"
          operationName "spring.consume"
          resourceName "TestListener.observeAsync"
          spanType DDSpanTypes.MESSAGE_CONSUMER
          errored false
          measured true
          childOf(sendingSpan)
          tags {
            "$Tags.COMPONENT" "spring-messaging"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CONSUMER
            defaultTags(true)
          }
        }
        // Child span created inside the CompletableFuture proves spring.consume was active
        span {
          operationName "async.child"
          childOf(span(0))
        }
      }
      trace(1) {
        deleteMessageBatch(it, address, "SpringListenerSQSAsync")
      }
    }

    cleanup:
    listener?.releaseAsyncObservation()
    context.close()
  }

  static sendMessage(TraceAssert traceAssert, InetSocketAddress address, DDSpan parentSpan, String queueName = "SpringListenerSQS") {
    traceAssert.span {
      serviceName "sqs"
      operationName "aws.http"
      resourceName "Sqs.SendMessage"
      spanType DDSpanTypes.HTTP_CLIENT
      errored false
      measured true
      childOf(parentSpan)
      tags {
        "$Tags.COMPONENT" "java-aws-sdk"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
        "$Tags.HTTP_METHOD" "POST"
        "$Tags.HTTP_STATUS" 200
        "$Tags.PEER_PORT" address.port
        "$Tags.PEER_HOSTNAME" "localhost"
        "aws.service" "Sqs"
        "aws_service" "Sqs"
        "aws.operation" "SendMessage"
        "aws.agent" "java-aws-sdk"
        "aws.queue.url" "http://localhost:${address.port}/000000000000/${queueName}"
        "aws.queue.name" queueName
        "aws.requestId" REQUEST_ID
        "queuename" queueName
        urlTags("http://localhost:${address.port}/", SpringListenerSQSTest.expectedQueryParams("SendMessage"))
        defaultTags()
      }
    }
  }

  static getQueueUrl(TraceAssert traceAssert, InetSocketAddress address, DDSpan parentSpan, String queueName = "SpringListenerSQS") {
    traceAssert.span {
      serviceName "java-aws-sdk"
      operationName "aws.http"
      resourceName "Sqs.GetQueueUrl"
      spanType DDSpanTypes.HTTP_CLIENT
      errored false
      measured true
      childOf(parentSpan)
      tags {
        "$Tags.COMPONENT" "java-aws-sdk"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
        "$Tags.HTTP_METHOD" "POST"
        "$Tags.HTTP_STATUS" 200
        "$Tags.PEER_PORT" address.port
        "$Tags.PEER_HOSTNAME" "localhost"
        "aws.service" "Sqs"
        "aws_service" "Sqs"
        "aws.operation" "GetQueueUrl"
        "aws.agent" "java-aws-sdk"
        "aws.queue.name" queueName
        "aws.requestId" REQUEST_ID
        "queuename" queueName
        urlTags("http://localhost:${address.port}/", SpringListenerSQSTest.expectedQueryParams("GetQueueUrl"))
        defaultTags()
      }
    }
  }

  static receiveMessage(TraceAssert traceAssert, InetSocketAddress address, DDSpan parentSpan, String queueName = "SpringListenerSQS") {
    traceAssert.span {
      serviceName "sqs"
      operationName "aws.http"
      resourceName "Sqs.ReceiveMessage"
      spanType DDSpanTypes.MESSAGE_CONSUMER
      errored false
      measured true
      childOf(parentSpan)
      tags {
        "$Tags.COMPONENT" "java-aws-sdk"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CONSUMER
        "aws.service" "Sqs"
        "aws_service" "Sqs"
        "aws.operation" "ReceiveMessage"
        "aws.agent" "java-aws-sdk"
        "aws.queue.url" "http://localhost:${address.port}/000000000000/${queueName}"
        "aws.queue.name" queueName
        "aws.requestId" REQUEST_ID
        "queuename" queueName
        defaultTags(true)
      }
    }
  }

  static springSqsListener(TraceAssert traceAssert, DDSpan parentSpan) {
    traceAssert.span {
      serviceName "my-service"
      operationName "spring.consume"
      resourceName "TestListener.observe"
      spanType DDSpanTypes.MESSAGE_CONSUMER
      errored false
      measured true
      childOf(parentSpan)
      tags {
        "$Tags.COMPONENT" "spring-messaging"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CONSUMER
        defaultTags(true)
      }
    }
  }

  static deleteMessageBatch(TraceAssert traceAssert, InetSocketAddress address, String queueName = "SpringListenerSQS") {
    traceAssert.span {
      serviceName "sqs"
      operationName "aws.http"
      resourceName "Sqs.DeleteMessageBatch"
      spanType DDSpanTypes.HTTP_CLIENT
      errored false
      measured true
      parent()
      tags {
        "$Tags.COMPONENT" "java-aws-sdk"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
        "$Tags.HTTP_METHOD" "POST"
        "$Tags.HTTP_STATUS" 200
        "$Tags.PEER_PORT" address.port
        "$Tags.PEER_HOSTNAME" "localhost"
        "aws.service" "Sqs"
        "aws_service" "Sqs"
        "aws.operation" "DeleteMessageBatch"
        "aws.agent" "java-aws-sdk"
        "aws.queue.url" "http://localhost:${address.port}/000000000000/${queueName}"
        "aws.queue.name" queueName
        "aws.requestId" REQUEST_ID
        "queuename" queueName
        urlTags("http://localhost:${address.port}/", SpringListenerSQSTest.expectedQueryParams("DeleteMessageBatch"))
        defaultTags()
      }
    }
  }
}
