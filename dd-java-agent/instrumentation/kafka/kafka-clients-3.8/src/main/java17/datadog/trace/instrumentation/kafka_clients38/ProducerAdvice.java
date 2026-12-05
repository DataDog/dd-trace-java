package datadog.trace.instrumentation.kafka_clients38;

import static datadog.trace.api.KnownTags.TOMBSTONE;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.JAVA_KAFKA;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.KAFKA_PRODUCE;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.PRODUCER_DECORATE;
import static datadog.trace.instrumentation.kafka_common.Utils.hasHeaders;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.instrumentation.kafka_common.ClusterIdHolder;
import datadog.trace.instrumentation.kafka_common.MetadataState;
import java.util.concurrent.Future;
import net.bytebuddy.asm.Advice;
import org.apache.kafka.clients.Metadata;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.clients.producer.internals.FutureRecordMetadata;
import org.apache.kafka.clients.producer.internals.Sender;

public class ProducerAdvice {

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextScope onEnter(
      @Advice.FieldValue("producerConfig") ProducerConfig producerConfig,
      @Advice.FieldValue("sender") Sender sender,
      @Advice.FieldValue("metadata") Metadata metadata,
      @Advice.Argument(value = 0, readOnly = false) ProducerRecord record,
      @Advice.Argument(value = 1, readOnly = false) Callback callback) {
    MetadataState metadataState =
        InstrumentationContext.get(Metadata.class, MetadataState.class).get(metadata);
    String clusterId = metadataState != null ? metadataState.clusterId : null;

    // Set cluster ID for Schema Registry instrumentation, which only reports to Data Streams
    if (clusterId != null && traceConfig().isDataStreamsEnabled()) {
      ClusterIdHolder.set(clusterId);
    }

    // Try to extract existing trace context from record headers, which most records don't have
    final AgentSpanContext extractedContext =
        hasHeaders(record.headers())
            ? extractContextAndGetSpanContext(record.headers(), TextMapExtractAdapter.GETTER)
            : null;

    final AgentSpan localActiveSpan = activeSpan();

    final AgentSpan span;
    final AgentSpan callbackParentSpan;

    if (extractedContext != null) {
      span = startSpan(JAVA_KAFKA.toString(), KAFKA_PRODUCE, extractedContext);
      callbackParentSpan = span;
    } else {
      span = startSpan(JAVA_KAFKA.toString(), KAFKA_PRODUCE);
      callbackParentSpan = localActiveSpan;
    }
    PRODUCER_DECORATE.afterStart(span);
    PRODUCER_DECORATE.onProduce(span, record, producerConfig, clusterId);
    // the span lasts until the broker's acknowledgement: a bounded call to the cluster
    if (LogicalTasks.hasLiveTraces()) {
      LogicalTasks.forkClientCall(span, LogicalTasks.boundedCallType("java-kafka", null));
    }

    callback = new KafkaProducerCallback(callback, callbackParentSpan, span, clusterId);

    if (record.value() == null) {
      span.setTag(TOMBSTONE, true);
    }

    return activateSpan(span);
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void stopSpan(
      @Advice.Enter final ContextScope scope,
      @Advice.Return final Future<RecordMetadata> future,
      @Advice.Thrown final Throwable throwable) {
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
    if (future instanceof FutureRecordMetadata && LogicalTasks.hasLiveTraces()) {
      // a thread that blocks on the future waits for this call: the wait is the call's time
      AgentSpan sent = spanFromScope(scope);
      LogicalTask call = sent != null ? LogicalTasks.openClientCall(sent) : null;
      if (call != null) {
        InstrumentationContext.get(FutureRecordMetadata.class, LogicalTask.class)
            .put((FutureRecordMetadata) future, call);
      }
    }
    scope.close();
    if (span != null) {
      span.finish();
    }
  }
}
