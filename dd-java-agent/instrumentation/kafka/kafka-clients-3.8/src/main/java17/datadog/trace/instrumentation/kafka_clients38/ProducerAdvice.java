package datadog.trace.instrumentation.kafka_clients38;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.api.KnownTags.TOMBSTONE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.JAVA_KAFKA;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.KAFKA_PRODUCE;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.PRODUCER_DECORATE;
import static datadog.trace.instrumentation.kafka_common.Utils.hasHeaders;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.kafka_common.ClusterIdHolder;
import datadog.trace.instrumentation.kafka_common.MetadataState;
import net.bytebuddy.asm.Advice;
import org.apache.kafka.clients.Metadata;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.internals.Sender;

public class ProducerAdvice {

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextScope onEnter(
      @Advice.FieldValue("producerConfig") ProducerConfig producerConfig,
      @Advice.FieldValue("sender") Sender sender,
      @Advice.FieldValue("metadata") Metadata metadata,
      @Advice.Argument(value = 0, readOnly = false) ProducerRecord record,
      @Advice.Argument(value = 1, readOnly = false) Callback callback) {
    // getOrCreate, so a send that starts before the first metadata update shares the state that
    // update records the cluster ID on, and the callback can read it then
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

    final AgentSpan localActiveSpan = activeSpan();

    final AgentSpan span;
    final AgentSpan callbackParentSpan;

    if (extractedSpan != null) {
      span = startSpan(JAVA_KAFKA.toString(), KAFKA_PRODUCE, extractedSpan.spanContext());
      callbackParentSpan = span;
    } else {
      span = startSpan(JAVA_KAFKA.toString(), KAFKA_PRODUCE);
      callbackParentSpan = localActiveSpan;
    }
    PRODUCER_DECORATE.afterStart(span);
    PRODUCER_DECORATE.onProduce(span, record, producerConfig, clusterId);

    // Keep the caller's baggage unless the record supplies its own.
    Context context = currentContext();
    Baggage baggage = Baggage.fromContext(extractedContext);
    if (baggage != null) {
      context = context.with(baggage);
    }
    callback =
        new KafkaProducerCallback(
            callback,
            callbackParentSpan == null ? context : context.with(callbackParentSpan),
            span,
            clusterId,
            metadataState);

    if (record.value() == null) {
      span.setTag(TOMBSTONE, true);
    }

    return context.with(span).attach();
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
