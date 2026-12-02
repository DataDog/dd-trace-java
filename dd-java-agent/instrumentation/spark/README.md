# Spark application Span Links

Independent non-streaming Spark application traces are opt-in. They are enabled when either
`DD_DATA_JOBS_SPARK_SPAN_LINKS` (`dd.data.jobs.spark.span-links`) or
`DD_DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED` is `true`; both default to `false`. Spark/Data Jobs
instrumentation must still be enabled separately. The effective mode is captured when the driver
listener is constructed, so rollback requires disabling both flags and restarting the driver.

In enabled mode, an ordinary non-streaming Spark application has one `spark.application` root
for its lifetime. OpenLineage execution context is linked from the driver application root.

On Databricks, identified non-streaming task runs instead get their own synthetic
`spark.application` roots, even on a shared driver. The listener identifies each run by its job
ID, job run ID (when available), task run ID, and repair attempt. Only the task root links to
the Databricks execution; its SQL and direct-job descendants use local parentage.

These roots retain OpenLineage metadata, but neither task nor driver roots carry OpenLineage
links. OpenLineage setup alone does not create a Databricks driver root.

`DD_DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS` controls how long a task root stays
open after its SQL executions and direct Spark jobs finish (default: 30 seconds). Nested jobs
and stages may advance the last observed work timestamp while a task root is pending, but do
not keep it active or reset its idle deadline. The root ends at the last observed work timestamp,
or is finalized when the driver terminates. The listener retains only
parent IDs for finished tasks in a bounded cache: late work can reuse those IDs while cached
and can start another root after eviction. The cache is cleared when the driver ends.
Unidentified work or new entries that exceed a tracking limit use the driver application trace
without a Databricks link. Explicit driver failures remain on a separate driver application trace.

Structured Streaming and mixed batch/streaming drivers are not part of this rollout. The optional
`spark-executor` instrumentation also remains separate and does not join executor diagnostic
traces to the driver trace.

The tracer no longer emits `_dd.trace_id` in `spark.openlineage.run.tags`, in either legacy or
independent-trace mode. Service, process, application ID, and optional environment tags are
unchanged.

Delivery uses the tracer's existing partial-flush settings. A lower threshold can make completed
children visible while the application root is open. With partial flush disabled, or below the
configured threshold, completed children may remain buffered until their root finishes.
