import static datadog.trace.agent.test.utils.TraceUtils.basicSpan

import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedTransportChannelProvider
import com.google.api.gax.rpc.TransportChannelProvider
import com.google.cloud.pubsub.v1.AckReplyConsumer
import com.google.cloud.pubsub.v1.AckReplyConsumerWithResponse
import com.google.cloud.pubsub.v1.MessageReceiver
import com.google.cloud.pubsub.v1.MessageReceiverWithAckResponse
import com.google.cloud.pubsub.v1.Publisher
import com.google.cloud.pubsub.v1.Subscriber
import com.google.cloud.pubsub.v1.SubscriptionAdminClient
import com.google.cloud.pubsub.v1.SubscriptionAdminSettings
import com.google.cloud.pubsub.v1.TopicAdminClient
import com.google.cloud.pubsub.v1.TopicAdminSettings
import com.google.protobuf.ByteString
import com.google.pubsub.v1.PubsubMessage
import com.google.pubsub.v1.PushConfig
import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import datadog.environment.OperatingSystem
import datadog.trace.agent.test.asserts.TraceAssert
import datadog.trace.agent.test.naming.VersionedNamingTestBase
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.DDTags
import datadog.trace.api.config.GeneralConfig
import datadog.trace.api.config.TraceInstrumentationConfig
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.core.DDSpan
import datadog.trace.core.datastreams.StatsGroup
import datadog.trace.instrumentation.grpc.client.GrpcClientDecorator
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import org.testcontainers.containers.PubSubEmulatorContainer
import org.testcontainers.utility.DockerImageName
import spock.lang.IgnoreIf
import spock.lang.Shared
import spock.util.concurrent.PollingConditions

@IgnoreIf(reason = "Requires a Docker environment capable of running Linux Testcontainers", inherited = true, value = {
  OperatingSystem.isWindows()
})
abstract class PubSubTest extends VersionedNamingTestBase {
  private static final String PROJECT_ID = "dd-trace-java"

  private static final String TOPIC_ID = "test-topic"

  private static final String SUBSCRIPTION_ID = "my-subscription"

  // a subscription in another project, named unlike its topic
  private static final String OTHER_PROJECT_ID = "dd-trace-java-other"

  private static final String CROSS_PROJECT_SUBSCRIPTION_ID = "warehouse-orders"

  @Shared
  PubSubEmulatorContainer emulator

  @Shared
  ManagedChannel channel

  @Shared
  TransportChannelProvider transportChannelProvider

  @Shared
  def noCredentialsProvider = NoCredentialsProvider.create()

  @Shared
  String subscriptionName

  @Override
  String operation() {
    //specialized methods below
    null
  }

  boolean shadowGrpcSpans() {
    true
  }

  abstract String operationForConsumer()

  abstract String operationForProducer()

  protected boolean expectsServiceNameSource() {
    false
  }

  Object createMessageReceiver(final CountDownLatch latch) {
    return new MessageReceiver() {
        @Override
        void receiveMessage(PubsubMessage message, AckReplyConsumer consumer) {
          consumer.ack()
          latch.countDown()
        }
      }
  }

  def setupSpec() {
    def image = DockerImageName.parse(System.getProperty("test.pubsub.image"))
      .asCompatibleSubstituteFor("gcr.io/google.com/cloudsdktool/google-cloud-cli")
    emulator = new PubSubEmulatorContainer(image)
    emulator.start()
    channel = ManagedChannelBuilder.forTarget(emulator.getEmulatorEndpoint()).usePlaintext().build()
    transportChannelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
    createTopic(TOPIC_ID)
    subscriptionName = createSubscription(SUBSCRIPTION_ID, TOPIC_ID).getName()
  }

  def cleanupSpec() {
    channel.shutdown()
    emulator.stop()
  }

  def createTopic(String topicId) throws IOException {
    TopicAdminSettings topicAdminSettings = TopicAdminSettings
    .newBuilder()
    .setTransportChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    try (TopicAdminClient topicAdminClient = TopicAdminClient.create(topicAdminSettings)) {
      TopicName topicName = TopicName.of(PROJECT_ID, topicId)
      topicAdminClient.createTopic(topicName)
    }
  }

  def createSubscription(String subscriptionId, String topicId) throws IOException {
    createSubscription(PROJECT_ID, subscriptionId, topicId)
  }

  def createSubscription(String projectId, String subscriptionId, String topicId) throws IOException {
    SubscriptionAdminSettings subscriptionAdminSettings = SubscriptionAdminSettings
    .newBuilder()
    .setTransportChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    try (final SubscriptionAdminClient subscriptionAdminClient = SubscriptionAdminClient.create(subscriptionAdminSettings)) {
      SubscriptionName subscriptionName = SubscriptionName.of(projectId, subscriptionId)
      subscriptionAdminClient.createSubscription(subscriptionName, TopicName.of(PROJECT_ID, topicId), PushConfig.getDefaultInstance(), 100)
    }
  }

  def deleteSubscription(String projectId, String subscriptionId) throws IOException {
    SubscriptionAdminSettings subscriptionAdminSettings = SubscriptionAdminSettings
    .newBuilder()
    .setTransportChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    try (final SubscriptionAdminClient subscriptionAdminClient = SubscriptionAdminClient.create(subscriptionAdminSettings)) {
      subscriptionAdminClient.deleteSubscription(SubscriptionName.of(projectId, subscriptionId))
    }
  }

  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(GeneralConfig.SERVICE_NAME, "A-service")
    injectSysConfig(GeneralConfig.DATA_STREAMS_ENABLED, isDataStreamsEnabled().toString())
    if (!shadowGrpcSpans()) {
      // only keep Publish and Acknowledge to make this test deterministic
      // (things might be called depending on the transport and the test will be flaky otherwise)
      injectSysConfig(TraceInstrumentationConfig.GOOGLE_PUBSUB_IGNORED_GRPC_METHODS,
      "google.pubsub.v1.Subscriber/ModifyAckDeadline,google.pubsub.v1.Subscriber/Pull,google.pubsub.v1.Subscriber/StreamingPull")
    }
  }

  def "trace is propagated between producer and consumer"() {
    setup:
    def publisher = Publisher
    .newBuilder(TopicName.of(PROJECT_ID, TOPIC_ID))
    .setChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    def latch = new CountDownLatch(1)


    def subscriber = Subscriber.newBuilder(subscriptionName, createMessageReceiver(latch))
    .setChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    subscriber.startAsync().awaitRunning()
    TEST_WRITER.clear()
    TEST_DATA_STREAMS_WRITER.clear()

    when:
    TraceUtils.runUnderTrace('parent', {
      publisher.publish(PubsubMessage.newBuilder().setData(ByteString.copyFrom('sometext', StandardCharsets.UTF_8)).build())
    })
    // wait for messages to be consumed
    latch.await()

    then:
    assertTraces(shadowGrpcSpans() ? 2 : 3, [
      compare            : { List<DDSpan> o1, List<DDSpan> o2 ->
        // trace will never be empty
        o1[0].localRootSpan.getTag(Tags.SPAN_KIND) <=> o2[0].localRootSpan.getTag(Tags.SPAN_KIND)
      },
    ] as Comparator) {
      final boolean expectsServiceNameSource = expectsServiceNameSource()
      trace(shadowGrpcSpans() ? 2 : 3) {
        sortSpansByStart()
        basicSpan(it, "parent")
        span {
          serviceName service()
          operationName operationForProducer()
          resourceName "Produce Topic test-topic"
          spanType DDSpanTypes.MESSAGE_PRODUCER
          errored false
          measured true
          childOfPrevious()
          tags {
            "$Tags.COMPONENT" "java-google-pubsub"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_PRODUCER
            "$InstrumentationTags.GCP_PUBSUB_TOPIC_NAME" "projects/$PROJECT_ID/topics/$TOPIC_ID"
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            if (expectsServiceNameSource) {
              serviceNameSource "java-google-pubsub"
            }
            defaultTagsNoPeerService()
          }
        }
        // Publish
        if (!shadowGrpcSpans()) {
          grpcSpans(it)
        }

        assert span(1) != null
      }

      if (!shadowGrpcSpans()) {
        // Acknowledge
        trace(1) {
          grpcSpans(it, "A-service", true)
        }
      }
      trace(1) {
        span {
          serviceName service()
          operationName operationForConsumer()
          resourceName "Consume Subscription my-subscription"
          spanType DDSpanTypes.MESSAGE_CONSUMER
          topLevel true
          errored false
          measured true
          tags {
            "$Tags.COMPONENT" "java-google-pubsub"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CONSUMER
            // the received message does not name its topic, so only the subscription is known
            "$InstrumentationTags.GCP_PUBSUB_SUBSCRIPTION_NAME" "projects/$PROJECT_ID/subscriptions/$SUBSCRIPTION_ID"
            if (this.isDataStreamsEnabled()) {
              "$DDTags.PATHWAY_HASH" String
            }
            if (expectsServiceNameSource) {
              serviceNameSource "java-google-pubsub"
            }
            defaultTags(true)
          }
        }
      }
    }
    and:
    if (isDataStreamsEnabled()) {
      TEST_DATA_STREAMS_WRITER.waitForGroups(2)

      StatsGroup sendStat = TEST_DATA_STREAMS_WRITER.groups.find { it.parentHash == 0}
      verifyAll (sendStat) {
        tags.hasAllTags("direction:out" , "topic:test-topic", "type:google-pubsub")
      }
      StatsGroup receiveStat = TEST_DATA_STREAMS_WRITER.groups.find { it.parentHash == sendStat.hash}
      verifyAll(receiveStat) {
        tags.hasAllTags("direction:in" , "subscription:my-subscription", "type:google-pubsub")
        pathwayLatency.count == 1
        pathwayLatency.minValue > 0.0
        edgeLatency.count == 1
        edgeLatency.minValue > 0.0
        payloadSize.minValue > 0.0
      }
    }
    cleanup:
    publisher.shutdown()
    subscriber.stopAsync().awaitTerminated()
  }


  def "topic and subscription paths keep their own projects"() {
    setup:
    def publisher = Publisher
    .newBuilder(TopicName.of(PROJECT_ID, TOPIC_ID))
    .setChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    // created here, not in setupSpec, so it holds no messages published by other tests
    createSubscription(OTHER_PROJECT_ID, CROSS_PROJECT_SUBSCRIPTION_ID, TOPIC_ID)
    def crossProjectSubscription = SubscriptionName.of(OTHER_PROJECT_ID, CROSS_PROJECT_SUBSCRIPTION_ID).toString()
    def latch = new CountDownLatch(1)
    def subscriber = Subscriber.newBuilder(crossProjectSubscription, createMessageReceiver(latch))
    .setChannelProvider(transportChannelProvider)
    .setCredentialsProvider(noCredentialsProvider)
    .build()
    subscriber.startAsync().awaitRunning()
    TEST_WRITER.clear()

    when:
    publisher.publish(PubsubMessage.newBuilder().setData(ByteString.copyFrom('cross', StandardCharsets.UTF_8)).build()).get()
    latch.await()

    then:
    new PollingConditions(timeout: 10).eventually {
      def spans = TEST_WRITER.flatten()
      def produceSpan = spans.find { it.getTag(Tags.SPAN_KIND) == Tags.SPAN_KIND_PRODUCER }
      def consumeSpan = spans.find { it.getTag(Tags.SPAN_KIND) == Tags.SPAN_KIND_CONSUMER }
      assert produceSpan != null
      assert consumeSpan != null
      assert produceSpan.getTag(InstrumentationTags.GCP_PUBSUB_TOPIC_NAME) == "projects/$PROJECT_ID/topics/$TOPIC_ID".toString()
      assert produceSpan.getTag(InstrumentationTags.GCP_PUBSUB_SUBSCRIPTION_NAME) == null
      assert consumeSpan.getTag(InstrumentationTags.GCP_PUBSUB_SUBSCRIPTION_NAME) == crossProjectSubscription
      // the topic is unknown on the consumer and not derived from the subscription
      assert consumeSpan.getTag(InstrumentationTags.GCP_PUBSUB_TOPIC_NAME) == null
    }

    cleanup:
    publisher.shutdown()
    subscriber.stopAsync().awaitTerminated()
    deleteSubscription(OTHER_PROJECT_ID, CROSS_PROJECT_SUBSCRIPTION_ID)
  }

  def grpcSpans(TraceAssert traceAssert, String service = service(), boolean traceRoot = false) {
    traceAssert.span {
      serviceName service
      operationName GrpcClientDecorator.OPERATION_NAME.toString()
      resourceName { true }
      spanType DDSpanTypes.RPC
      errored false
      measured true
      if (traceRoot) {
        topLevel true
      } else {
        childOfPrevious()
      }
      tags {
        "$Tags.COMPONENT" "grpc-client"
        "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
        "request.type" { String }
        "response.type" { String }
        "$Tags.RPC_SERVICE" { String }
        "status.code" { String }
        "grpc.status.code" { String }
        "$InstrumentationTags.GRPC_STATUS_CODE" { Integer }
        if (this.isDataStreamsEnabled()) {
          "$DDTags.PATHWAY_HASH" String
        }
        "$Tags.PEER_HOSTNAME" emulator.getHost()
        "$Tags.PEER_HOST_IPV4" "127.0.0.1"
        "$Tags.PEER_PORT" { Integer }
        peerServiceFrom(Tags.RPC_SERVICE)
        defaultTags()
      }
    }
  }
}

class PubSubNamingV0Test extends PubSubTest {
  @Override
  String operationForConsumer() {
    "google-pubsub.consume"
  }

  @Override
  String operationForProducer() {
    "google-pubsub.produce"
  }

  @Override
  int version() {
    return 0
  }

  @Override
  String service() {
    "google-pubsub"
  }
}

class PubSubNamingV0NoLegacyTracingForkedTest extends PubSubNamingV0Test {
  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig("dd.google-pubsub.legacy.tracing.enabled", "false")
  }

  @Override
  protected boolean expectsServiceNameSource() {
    true
  }

  @Override
  String service() {
    "A-service"
  }
}


class PubSubNamingV1ForkedTest extends PubSubTest {
  @Override
  String operationForConsumer() {
    "gcp.pubsub.process"
  }

  @Override
  String operationForProducer() {
    "gcp.pubsub.send"
  }

  @Override
  int version() {
    return 1
  }

  @Override
  String service() {
    "A-service"
  }
}

class PubSubLogGrpcSpansForkedTest extends PubSubNamingV0Test {
  @Override
  boolean shadowGrpcSpans() {
    false
  }
}

class PubSubMessageReceiverWithAckResponseTest extends PubSubNamingV0Test {
  @Override
  Object createMessageReceiver(CountDownLatch latch) {
    new MessageReceiverWithAckResponse() {
      @Override
      void receiveMessage(PubsubMessage message, AckReplyConsumerWithResponse consumer) {
        consumer.ack().get()
        latch.countDown()
      }
    }
  }
}

class PubSubDataStreamEnabledForkedTest extends PubSubNamingV0Test {
  @Override
  protected boolean isDataStreamsEnabled() {
    return true
  }
}
