package datadog.trace.instrumentation.kafka_clients;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers.hasClassNamed;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.api.KnownTags.TOMBSTONE;
import static datadog.trace.api.datastreams.DataStreamsContext.fromTagsWithoutCheckpoint;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.createWithClusterId;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.DSM_CONCERN;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.JAVA_KAFKA;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.KAFKA_PRODUCE;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.PRODUCER_DECORATE;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.TIME_IN_QUEUE_ENABLED;
import static datadog.trace.instrumentation.kafka_common.ConnectInternalTopics.isInternal;
import static datadog.trace.instrumentation.kafka_common.StreamingContext.STREAMING_CONTEXT;
import static datadog.trace.instrumentation.kafka_common.Utils.DSM_TRANSACTION_SOURCE_READER;
import static datadog.trace.instrumentation.kafka_common.Utils.hasHeaders;
import static datadog.trace.instrumentation.kafka_common.Utils.withExtractedBaggage;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPrivate;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.context.propagation.Propagator;
import datadog.context.propagation.Propagators;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.api.Config;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.DataStreamsTransactionExtractor;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.instrumentation.kafka_common.ClusterIdHolder;
import datadog.trace.instrumentation.kafka_common.KafkaConfigHelper;
import datadog.trace.instrumentation.kafka_common.MetadataState;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.kafka.clients.ApiVersions;
import org.apache.kafka.clients.Metadata;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.internals.Sender;
import org.apache.kafka.common.record.RecordBatch;

@AutoService(InstrumenterModule.class)
public final class KafkaProducerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public KafkaProducerInstrumentation() {
    super("kafka", "kafka-0.11");
  }

  @Override
  public String muzzleDirective() {
    return "before-3.8";
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    return not(hasClassNamed("org.apache.kafka.clients.MetadataRecoveryStrategy")); // < 3.8
  }

  @Override
  public String instrumentedType() {
    return "org.apache.kafka.clients.producer.KafkaProducer";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      packageName + ".KafkaDecorator",
      packageName + ".TextMapInjectAdapterInterface",
      packageName + ".TextMapInjectAdapter",
      packageName + ".TextMapExtractAdapter",
      packageName + ".NoopTextMapInjectAdapter",
      packageName + ".KafkaProducerCallback",
      "datadog.trace.instrumentation.kafka_common.StreamingContext",
      "datadog.trace.instrumentation.kafka_common.ClusterIdHolder",
      "datadog.trace.instrumentation.kafka_common.Utils",
      "datadog.trace.instrumentation.kafka_common.KafkaConfigHelper",
      "datadog.trace.instrumentation.kafka_common.PendingConfig",
      "datadog.trace.instrumentation.kafka_common.PendingConsumerGroupMember",
      "datadog.trace.instrumentation.kafka_common.MetadataState",
      "datadog.trace.instrumentation.kafka_common.ConnectInternalTopics",
    };
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "org.apache.kafka.clients.Metadata",
        "datadog.trace.instrumentation.kafka_common.MetadataState");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // The constructor that initialises the producer; the public Map and Properties overloads
    // delegate to it. It takes a ProducerConfig first, except in 2.1 to 2.7, where it takes the
    // config Map and six more arguments.
    transformer.applyAdvice(
        isConstructor()
            .and(
                takesArgument(0, named("org.apache.kafka.clients.producer.ProducerConfig"))
                    .or(takesArgument(0, named("java.util.Map")).and(takesArguments(7))))
            .and(takesArgument(1, named("org.apache.kafka.common.serialization.Serializer")))
            .and(takesArgument(2, named("org.apache.kafka.common.serialization.Serializer"))),
        KafkaProducerInstrumentation.class.getName() + "$ProducerConstructorAdvice");

    transformer.applyAdvices(
        isMethod()
            .and(isPublic())
            .and(named("send"))
            .and(takesArgument(0, named("org.apache.kafka.clients.producer.ProducerRecord")))
            .and(takesArgument(1, named("org.apache.kafka.clients.producer.Callback"))),
        KafkaProducerInstrumentation.class.getName() + "$ProducerAdvice",
        KafkaProducerInstrumentation.class.getName() + "$ContextPropagationAdvice");

    transformer.applyAdvice(
        isMethod()
            .and(isPrivate())
            .and(takesArgument(0, int.class))
            .and(named("ensureValidRecordSize")), // intercepting this call allows us to see the
        // estimated message size
        KafkaProducerInstrumentation.class.getName() + "$PayloadSizeAdvice");
  }

  public static class ProducerAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(
        @Advice.FieldValue("producerConfig") ProducerConfig producerConfig,
        @Advice.FieldValue("sender") Sender sender,
        @Advice.FieldValue("metadata") Metadata metadata,
        @Advice.Argument(value = 0, readOnly = false) ProducerRecord record,
        @Advice.Argument(value = 1, readOnly = false) Callback callback) {
      // getOrCreate: creates the state that the metadata update records the cluster ID on, if the
      // constructor advice didn't, so the callback can read it for sends before the first update
      MetadataState metadataState =
          InstrumentationContext.get(Metadata.class, MetadataState.class)
              .getOrCreate(metadata, MetadataState::new);
      String clusterId = metadataState.clusterId;

      // Set cluster ID for Schema Registry instrumentation, which only reports to Data Streams
      if (clusterId != null && traceConfig().isDataStreamsEnabled()) {
        ClusterIdHolder.set(clusterId);
      }

      // Try to extract existing trace context from record headers, which most records don't have
      final Context extractedContext =
          hasHeaders(record.headers())
              ? defaultPropagator()
                  .extract(rootContext(), record.headers(), TextMapExtractAdapter.GETTER)
              : rootContext();
      final AgentSpan extractedSpan = spanFromContext(extractedContext);

      final AgentSpan span;

      if (extractedSpan != null) {
        span = startSpan(JAVA_KAFKA.toString(), KAFKA_PRODUCE, extractedSpan.spanContext());
      } else {
        span = startSpan(JAVA_KAFKA.toString(), KAFKA_PRODUCE);
      }
      PRODUCER_DECORATE.afterStart(span);
      PRODUCER_DECORATE.onProduce(span, record, producerConfig, clusterId);

      Context context = withExtractedBaggage(currentContext(), extractedContext);
      Context producerContext = context.with(span);
      callback =
          new KafkaProducerCallback(
              callback,
              extractedSpan != null ? producerContext : context,
              span,
              clusterId,
              metadataState);

      if (record.value() == null) {
        span.setTag(TOMBSTONE, true);
      }

      return producerContext.attach();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void stopSpan(
        @Advice.Enter final ContextScope scope, @Advice.Thrown final Throwable throwable) {
      // Clear cluster ID from Schema Registry instrumentation
      ClusterIdHolder.clear();

      if (scope == null) {
        return;
      }
      // Kafka can throw before handing the send to its completion callback.
      AgentSpan span = throwable == null ? null : spanFromScope(scope);
      if (span != null) {
        PRODUCER_DECORATE.onError(span, throwable);
        PRODUCER_DECORATE.beforeFinish(span);
      }
      scope.close();
      if (span != null) {
        span.finish();
      }
    }
  }

  @AppliesOn(CONTEXT_TRACKING)
  public static class ContextPropagationAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.FieldValue("apiVersions") final ApiVersions apiVersions,
        @Advice.FieldValue("metadata") Metadata metadata,
        @Advice.Argument(value = 0, readOnly = false) ProducerRecord record) {
      Context context = currentContext();
      if (context == rootContext()) {
        return;
      }
      AgentSpan span = spanFromContext(context);
      TextMapInjectAdapterInterface setter = NoopTextMapInjectAdapter.NOOP_SETTER;
      // Do not inject headers for batch versions below 2
      // This is how similar check is being done in Kafka client itself:
      // https://github.com/apache/kafka/blob/05fcfde8f69b0349216553f711fdfc3f0259c601/clients/src/main/java/org/apache/kafka/common/record/MemoryRecordsBuilder.java#L411-L412
      // Also, do not inject headers if specified by JVM option or environment variable
      // This can help in mixed client environments where clients < 0.11 that do not support
      // headers attempt to read messages that were produced by clients > 0.11 and the magic
      // value of the broker(s) is >= 2
      if (apiVersions.maxUsableProduceMagic() >= RecordBatch.MAGIC_VALUE_V2
          && Config.get().isKafkaClientPropagationEnabled()
          && !Config.get().isKafkaClientPropagationDisabledForTopic(record.topic())) {
        setter = TextMapInjectAdapter.SETTER;
      }
      if (span == null && setter == NoopTextMapInjectAdapter.NOOP_SETTER) {
        return; // No headers can be written, and DSM needs a span.
      }
      // With DSM off the DSM propagator injects nothing, so skip building its tags and context.
      DataStreamsTags tags = null;
      if (span != null && traceConfig().isDataStreamsEnabled() && !isInternal(record.topic())) {
        MetadataState metadataState =
            InstrumentationContext.get(Metadata.class, MetadataState.class).get(metadata);
        String clusterId = metadataState != null ? metadataState.clusterId : null;
        tags = createWithClusterId("kafka", OUTBOUND, record.topic(), clusterId);
      }
      try {
        defaultPropagator().inject(context, record.headers(), setter);
        if (tags != null
            && (STREAMING_CONTEXT.isDisabledForTopic(record.topic())
                || STREAMING_CONTEXT.isSinkTopic(record.topic()))) {
          // inject the context in the headers, but delay sending the stats until we know the
          // message size.
          // The stats are saved in the pathway context and sent in PayloadSizeAdvice.
          Propagator dsmPropagator = Propagators.forConcern(DSM_CONCERN);
          DataStreamsContext dsmContext = fromTagsWithoutCheckpoint(tags);
          dsmPropagator.inject(span.with(dsmContext), record.headers(), setter);
        }
      } catch (final IllegalStateException e) {
        // headers must be read-only from reused record. try again with new one.
        record =
            new ProducerRecord<>(
                record.topic(),
                record.partition(),
                record.timestamp(),
                record.key(),
                record.value(),
                record.headers());

        defaultPropagator().inject(context, record.headers(), setter);
        if (tags != null
            && (STREAMING_CONTEXT.isDisabledForTopic(record.topic())
                || STREAMING_CONTEXT.isSinkTopic(record.topic()))) {
          Propagator dsmPropagator = Propagators.forConcern(DSM_CONCERN);
          DataStreamsContext dsmContext = fromTagsWithoutCheckpoint(tags);
          dsmPropagator.inject(span.with(dsmContext), record.headers(), setter);
        }
      }
      if (span != null) {
        if (TIME_IN_QUEUE_ENABLED) {
          setter.injectTimeInQueue(record.headers());
        }
        AgentTracer.get()
            .getDataStreamsMonitoring()
            .trackTransaction(
                span,
                DataStreamsTransactionExtractor.Type.KAFKA_PRODUCE_HEADERS,
                record.headers(),
                DSM_TRANSACTION_SOURCE_READER);
      }
    }
  }

  public static class ProducerConstructorAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void captureConfiguration(
        @Advice.FieldValue("metadata") Metadata metadata,
        @Advice.FieldValue("producerConfig") ProducerConfig producerConfig) {
      MetadataState state =
          InstrumentationContext.get(Metadata.class, MetadataState.class)
              .getOrCreate(metadata, MetadataState::new);
      // Captured even with DSM off; only reported while DSM is enabled
      KafkaConfigHelper.storePendingProducerConfig(state, producerConfig);
    }
  }

  public static class PayloadSizeAdvice {

    /**
     * Instrumentation for the method KafkaProducer.ensureValidRecordSize that is called as part of
     * sending a kafka payload. This gives us access to an estimate of the payload size "for free",
     * that we send as a metric.
     */
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(value = 0) int estimatedPayloadSize) {
      // Take the saved point, so a later send on the same pathway that saves no point of its own,
      // such as one to a Kafka Connect internal topic from this send's callback, can't send it
      // again
      StatsPoint saved = activeSpan().spanContext().getPathwayContext().takeSavedStats();
      if (saved != null) {
        // create new stats including the payload size
        StatsPoint updated =
            new StatsPoint(
                saved.getTags(),
                saved.getHash(),
                saved.getParentHash(),
                saved.getAggregationHash(),
                saved.getTimestampNanos(),
                saved.getPathwayLatencyNano(),
                saved.getEdgeLatencyNano(),
                estimatedPayloadSize,
                saved.getServiceNameOverride());
        // then send the point
        AgentTracer.get().getDataStreamsMonitoring().add(updated);
      }
    }
  }
}
