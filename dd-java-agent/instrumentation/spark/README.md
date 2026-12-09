# Spark application Span Links

Independent Spark application traces for batch work are opt-in. They are enabled when either
`DD_DATA_JOBS_SPARK_SPAN_LINKS_ENABLED` (`dd.data.jobs.spark_span_links.enabled`) or
`DD_DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED` is `true`; both default to `false`. Spark/Data Jobs
instrumentation must still be enabled separately. The effective mode is captured when the driver
listener is constructed, so rollback requires disabling both flags and restarting the driver.

In enabled mode, one `spark.application` root represents the lifetime of a Spark driver that performs
batch work, including drivers that also run Structured Streaming. Its trace ID is reserved before
OpenLineage forwarding, but the span is created lazily when batch work starts (or at completion for
an application with no jobs). OpenLineage execution context is linked from that root.

Databricks drivers are not part of this rollout: with either flag enabled they keep the existing
topology, where Spark spans are parented to the Databricks task and no `spark.application` span is
emitted. A shared Databricks driver runs many task runs, so task-level traces are introduced
separately.

Structured Streaming keeps its per-microbatch `spark.streaming_batch` traces. Streaming-only drivers
with completed microbatches do not emit an application-lifetime `spark.application`, even when
OpenLineage parent metadata is present. Mixed batch/streaming drivers retain the application trace
for batch work alongside separate microbatch traces. The optional `spark-executor` instrumentation
also remains separate and does not join executor diagnostic traces to the driver trace.

Delivery uses the tracer's existing partial-flush settings. A lower threshold can make completed
children visible while the application root is open. With partial flush disabled, or below the
configured threshold, completed children may remain buffered until application termination.
