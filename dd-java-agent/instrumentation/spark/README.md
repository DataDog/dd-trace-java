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

In enabled mode on EMR Serverless, the application root links to the AWS job attempt using its
account, region, application, job run, and attempt IDs. It also links to OpenLineage execution
context when available. With both flags disabled, Spark keeps its standard trace behavior.

On Databricks, a shared driver runs many task runs, so with either flag enabled each job task run
gets its own `spark.application` span instead: the root of a new trace, with one span link to the
run's `databricks.task` span. It is built when the run closes, either after
`DD_DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS` (default 60) seconds without activity,
checked on driver heartbeats and at job or SQL end, or at application shutdown. Its top-level
`spark.sql` / `spark.job` children are sent as soon as they finish and keep the `databricks_*`
tags. Jobs of a task run that has already closed are tagged `_dd.spark.late_to_task_run`: a job
whose SQL execution is still open stays under its `spark.sql` span, otherwise its top-level span is
parented to `databricks.task` as before. The root is only sent once the run has been idle for the
timeout, so it shows up at least one timeout after the run's last activity. Raise the timeout for
tasks with long driver-only work between Spark jobs, so later jobs are not tagged late. Lower it
to see traces sooner. Streaming and interactive work without job and task run IDs are unchanged.
With neither flag set, Databricks keeps the existing topology, where Spark spans are parented to
the Databricks task and no `spark.application` span is emitted.

Structured Streaming keeps its per-microbatch `spark.streaming_batch` traces. Streaming-only drivers
with completed microbatches do not emit an application-lifetime `spark.application`, even when
OpenLineage parent metadata is present. Mixed batch/streaming drivers retain the application trace
for batch work alongside separate microbatch traces. The optional `spark-executor` instrumentation
also remains separate and does not join executor diagnostic traces to the driver trace.

Delivery uses the tracer's existing partial-flush settings. A lower threshold can make completed
children visible while the application root is open. With partial flush disabled, or below the
configured threshold, completed children may remain buffered until application termination. This
applies to the non-Databricks root only: on Databricks, children are not buffered.
