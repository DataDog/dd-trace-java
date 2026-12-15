package datadog.trace.instrumentation.kafka_clients;

import static datadog.trace.api.KnownTags.MESSAGING_KAFKA_CLUSTER_ID;
import static datadog.trace.api.KnownTags.OFFSET;
import static datadog.trace.api.KnownTags.PARTITION;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.PRODUCER_DECORATE;
import static datadog.trace.instrumentation.kafka_common.ConnectInternalTopics.isInternal;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.datastreams.DataStreamsServiceName;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.instrumentation.kafka_common.MetadataState;
import javax.annotation.Nullable;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.RecordMetadata;

public class KafkaProducerCallback implements Callback {
  private final Callback callback;
  private final Context parent;
  private final AgentSpan span;
  // The sender's Data Streams service name: the callback runs on the producer's network thread
  private final String serviceName;
  @Nullable private final MetadataState metadataState;
  @Nullable private String clusterId;

  public KafkaProducerCallback(
      final Callback callback,
      final Context parent,
      final AgentSpan span,
      @Nullable final String clusterId,
      @Nullable final MetadataState metadataState) {
    this.callback = callback;
    this.span = span;
    this.serviceName =
        traceConfig().isDataStreamsEnabled()
            ? AgentTracer.get().getDataStreamsMonitoring().getThreadServiceName()
            : null;
    // The callback runs under the sender's context. Add the sender's name, which may come from
    // its thread rather than its context, so nested sends in the callback report under it too.
    this.parent = serviceName != null ? DataStreamsServiceName.with(parent, serviceName) : parent;
    this.clusterId = clusterId;
    this.metadataState = metadataState;
  }

  @Override
  public void onCompletion(final RecordMetadata metadata, final Exception exception) {
    if (metadata != null) {
      span.setTag(PARTITION, metadata.partition());
      span.setTag(OFFSET, metadata.offset());
    }
    if (clusterId == null && metadataState != null) {
      // A send that starts before the producer's first metadata update has no cluster ID yet; the
      // update it waited for has recorded it by now.
      clusterId = metadataState.clusterId;
      if (clusterId != null) {
        span.setTag(MESSAGING_KAFKA_CLUSTER_ID, clusterId);
      }
    }
    PRODUCER_DECORATE.onError(span, exception);
    PRODUCER_DECORATE.beforeFinish(span);
    span.finish();
    // Nested sends and backlogs report under the sender's name, as on the sending thread
    try (ContextScope scope =
        serviceName != null ? DataStreamsServiceName.attach(serviceName) : null) {
      completeAfterSpan(metadata, exception);
    }
  }

  private void completeAfterSpan(final RecordMetadata metadata, final Exception exception) {
    if (callback != null) {
      // Avoid allocating a legacy scope just to reattach an already-current root context.
      if (parent == Context.root() && Context.current() == parent) {
        callback.onCompletion(metadata, exception);
      } else {
        try (final ContextScope scope = parent.attach()) {
          callback.onCompletion(metadata, exception);
        }
      }
    }
    // trackBacklog is a no-op with DSM off, so skip building its tags.
    if (metadata == null
        || exception != null
        || metadata.partition() < 0
        || !traceConfig().isDataStreamsEnabled()
        || isInternal(metadata.topic())) {
      return;
    }

    DataStreamsTags tags =
        DataStreamsTags.createWithPartition(
            "kafka_produce",
            metadata.topic(),
            String.valueOf(metadata.partition()),
            clusterId,
            null);
    AgentTracer.get().getDataStreamsMonitoring().trackBacklog(tags, metadata.offset());
  }
}
