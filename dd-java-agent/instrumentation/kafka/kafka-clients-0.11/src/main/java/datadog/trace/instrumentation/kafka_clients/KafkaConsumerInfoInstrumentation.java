package datadog.trace.instrumentation.kafka_clients;

import static datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers.hasClassNamed;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.api.KnownTags.KAFKA_RECORDS_COUNT;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.JAVA_KAFKA;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.KAFKA_POLL;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.kafka_common.ClusterIdHolder;
import datadog.trace.instrumentation.kafka_common.KafkaConfigHelper;
import datadog.trace.instrumentation.kafka_common.MetadataState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.kafka.clients.Metadata;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.internals.ConsumerCoordinator;
import org.apache.kafka.common.errors.WakeupException;

/**
 * This instrumentation saves additional information from the KafkaConsumer, such as consumer group
 * and cluster ID, in the context store for later use.
 */
@AutoService(InstrumenterModule.class)
public final class KafkaConsumerInfoInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public KafkaConsumerInfoInstrumentation() {
    super("kafka", "kafka-0.11");
  }

  @Override
  public String muzzleDirective() {
    return "before-3.8";
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    // < 3.8
    return not(hasClassNamed("org.apache.kafka.clients.MetadataRecoveryStrategy"));
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> contextStores = new HashMap<>();
    contextStores.put(
        "org.apache.kafka.clients.Metadata",
        "datadog.trace.instrumentation.kafka_common.MetadataState"
    );
    contextStores.put(
        "org.apache.kafka.clients.consumer.ConsumerRecords",
        packageName + ".KafkaConsumerInfo"
    );
    contextStores.put(
        "org.apache.kafka.clients.consumer.internals.ConsumerCoordinator",
        packageName + ".KafkaConsumerInfo"
    );
    contextStores.put(
        "org.apache.kafka.clients.consumer.KafkaConsumer",
        packageName + ".KafkaConsumerInfo"
    );
    return contextStores;
  }

  @Override
  public String instrumentedType() {
    return "org.apache.kafka.clients.consumer.KafkaConsumer";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
        packageName + ".KafkaDecorator",
        packageName + ".KafkaConsumerInfo",
        packageName + ".KafkaConsumerInstrumentationHelper",
        "datadog.trace.instrumentation.kafka_common.ClusterIdHolder",
        "datadog.trace.instrumentation.kafka_common.KafkaConfigHelper",
        "datadog.trace.instrumentation.kafka_common.PendingConfig",
        "datadog.trace.instrumentation.kafka_common.PendingConsumerGroupMember",
        "datadog.trace.instrumentation.kafka_common.MetadataState"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor()
          .and(takesArgument(0, named("org.apache.kafka.clients.consumer.ConsumerConfig")))
          .and(takesArgument(1, named("org.apache.kafka.common.serialization.Deserializer")))
          .and(takesArgument(2, named("org.apache.kafka.common.serialization.Deserializer"))),
        KafkaConsumerInfoInstrumentation.class.getName() + "$ConstructorAdviceNot27"
    );
    // Note: On some Kafka versions, both constructors will be instrumented. This is OK as we will
    // override the context,
    // and the instrumentation will still work as expected.
    transformer.applyAdvice(
        isConstructor()
          .and(takesArgument(0, Map.class))
          .and(takesArgument(1, named("org.apache.kafka.common.serialization.Deserializer")))
          .and(takesArgument(2, named("org.apache.kafka.common.serialization.Deserializer"))),
        KafkaConsumerInfoInstrumentation.class.getName() + "$ConstructorAdvice27"
    );

    transformer.applyAdvice(
        isMethod()
          .and(isPublic())
          .and(named("poll"))
          .and(takesArguments(1))
          .and(returns(named("org.apache.kafka.clients.consumer.ConsumerRecords"))),
        KafkaConsumerInfoInstrumentation.class.getName() + "$RecordsAdvice"
    );
  }

  public static class ConstructorAdviceNot27 {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void captureGroup(
        @Advice.This KafkaConsumer consumer,
        @Advice.FieldValue("metadata") Metadata metadata,
        @Advice.FieldValue("coordinator") ConsumerCoordinator coordinator,
        @Advice.Argument(0) ConsumerConfig consumerConfig
    ) {
      String consumerGroup = consumerConfig.getString(ConsumerConfig.GROUP_ID_CONFIG);
      String normalizedConsumerGroup =
          consumerGroup != null && !consumerGroup.isEmpty() ? consumerGroup : null;

      List<String> bootstrapServersList =
          consumerConfig.getList(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG);
      String bootstrapServers = null;
      if (bootstrapServersList != null && !bootstrapServersList.isEmpty()) {
        bootstrapServers = String.join(",", bootstrapServersList);
      }
      // Keep the metadata even without Data Streams: MetadataInstrumentation records the cluster ID
      // on it, which consumer spans are tagged with.
      KafkaConsumerInfo kafkaConsumerInfo =
          new KafkaConsumerInfo(normalizedConsumerGroup, metadata, bootstrapServers);

      if (kafkaConsumerInfo.getConsumerGroup() != null
          || kafkaConsumerInfo.getClientMetadata() != null
          || kafkaConsumerInfo.getBootstrapServers() != null) {
        InstrumentationContext
          .get(KafkaConsumer.class, KafkaConsumerInfo.class)
          .put(consumer, kafkaConsumerInfo);
        if (coordinator != null) {
          InstrumentationContext
            .get(ConsumerCoordinator.class, KafkaConsumerInfo.class)
            .put(coordinator, kafkaConsumerInfo);
        }
      }
      // Captured even with DSM off; only reported while DSM is enabled
      MetadataState state = InstrumentationContext
        .get(Metadata.class, MetadataState.class)
        .getOrCreate(metadata, MetadataState::new);
      KafkaConfigHelper.storePendingConsumerConfig(state, normalizedConsumerGroup, consumerConfig);
    }

    public static void muzzleCheck(ConsumerRecord record) {
      // KafkaConsumerInstrumentation only applies for kafka versions with headers
      // Make an explicit call so KafkaConsumerGroupInstrumentation does the same
      record.headers();
    }
  }

  public static class ConstructorAdvice27 {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void captureGroup(
        @Advice.This KafkaConsumer consumer,
        @Advice.FieldValue("metadata") Metadata metadata,
        @Advice.FieldValue("coordinator") ConsumerCoordinator coordinator,
        @Advice.Argument(0) Map<String, Object> consumerConfig
    ) {
      if (InstrumentationContext.get(KafkaConsumer.class, KafkaConsumerInfo.class).get(consumer) != null) {
        // This constructor delegated to the ConsumerConfig one, whose advice already captured the
        // parsed config.
        return;
      }
      Object groupID = consumerConfig.get(ConsumerConfig.GROUP_ID_CONFIG);
      String consumerGroup = groupID instanceof String ? (String) groupID : null;
      String normalizedConsumerGroup =
          consumerGroup != null && !consumerGroup.isEmpty() ? consumerGroup : null;

      String bootstrapServers = KafkaConsumerInstrumentationHelper.bootstrapServers(consumerConfig.get(
          ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG
      ));
      // Keep the metadata even without Data Streams: MetadataInstrumentation records the cluster ID
      // on it, which consumer spans are tagged with.
      KafkaConsumerInfo kafkaConsumerInfo =
          new KafkaConsumerInfo(normalizedConsumerGroup, metadata, bootstrapServers);

      if (kafkaConsumerInfo.getConsumerGroup() != null
          || kafkaConsumerInfo.getClientMetadata() != null
          || kafkaConsumerInfo.getBootstrapServers() != null) {
        InstrumentationContext
          .get(KafkaConsumer.class, KafkaConsumerInfo.class)
          .put(consumer, kafkaConsumerInfo);
        if (coordinator != null) {
          InstrumentationContext
            .get(ConsumerCoordinator.class, KafkaConsumerInfo.class)
            .put(coordinator, kafkaConsumerInfo);
        }
      }
      // Captured even with DSM off; only reported while DSM is enabled. Only Kafka 2.7.x, which
      // lacks the ConsumerConfig constructor, gets here: it stores a copy of the raw map
      MetadataState state = InstrumentationContext
        .get(Metadata.class, MetadataState.class)
        .getOrCreate(metadata, MetadataState::new);
      KafkaConfigHelper.storePendingConsumerConfigIfAbsent(
          state,
          normalizedConsumerGroup,
          consumerConfig
      );
    }

    public static void muzzleCheck(ConsumerRecord record) {
      // KafkaConsumerInstrumentation only applies for kafka versions with headers
      // Make an explicit call so KafkaConsumerGroupInstrumentation does the same
      record.headers();
    }
  }

  /**
   * this method transfers the consumer group from the KafkaConsumer class key to the
   * ConsumerRecords key. This is necessary because in the poll method, we don't have access to the
   * KafkaConsumer class.
   */
  public static class RecordsAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(@Advice.This KafkaConsumer consumer) {
      boolean dataStreamsEnabled = traceConfig().isDataStreamsEnabled();
      // Set cluster ID in ClusterIdHolder for Schema Registry instrumentation
      KafkaConsumerInfo kafkaConsumerInfo =
          InstrumentationContext.get(KafkaConsumer.class, KafkaConsumerInfo.class).get(consumer);
      if (kafkaConsumerInfo != null && dataStreamsEnabled) {
        Metadata consumerMetadata = kafkaConsumerInfo.getClientMetadata();
        if (consumerMetadata != null) {
          MetadataState metadataState =
              InstrumentationContext
            .get(Metadata.class, MetadataState.class)
            .get(consumerMetadata);
          String clusterId = metadataState != null ? metadataState.clusterId : null;
          if (clusterId != null) {
            ClusterIdHolder.set(clusterId);
          }
        }
      }

      if (dataStreamsEnabled) {
        final AgentSpan span = startSpan(JAVA_KAFKA.toString(), KAFKA_POLL);
        return activateSpan(span);
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void captureGroup(
        @Advice.Enter final ContextScope scope,
        @Advice.This KafkaConsumer consumer,
        @Advice.Return ConsumerRecords records,
        @Advice.Thrown Throwable throwable
    ) {
      int recordsCount = 0;
      if (records != null) {
        KafkaConsumerInfo kafkaConsumerInfo =
            InstrumentationContext.get(KafkaConsumer.class, KafkaConsumerInfo.class).get(consumer);
        if (kafkaConsumerInfo != null) {
          InstrumentationContext
            .get(ConsumerRecords.class, KafkaConsumerInfo.class)
            .put(records, kafkaConsumerInfo);
        }
        recordsCount = records.count();
      }
      // Clear cluster ID from Schema Registry instrumentation
      ClusterIdHolder.clear();

      if (scope == null) {
        return;
      }
      AgentSpan span = spanFromScope(scope);
      span.setTag(KAFKA_RECORDS_COUNT, recordsCount);
      if (!(throwable instanceof WakeupException)) {
        span.addThrowable(throwable);
      }
      scope.close();
      span.finish();
    }
  }
}
