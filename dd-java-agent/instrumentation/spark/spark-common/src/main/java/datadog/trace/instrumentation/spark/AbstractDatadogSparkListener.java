package datadog.trace.instrumentation.spark;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import datadog.trace.api.Config;
import datadog.trace.api.DDTags;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.api.ProcessTags;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.api.sampling.SamplingMechanism;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.api.time.TimeSource;
import datadog.trace.bootstrap.InstanceStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.SpanLink;
import datadog.trace.util.Strings;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.apache.spark.ExceptionFailure;
import org.apache.spark.SparkConf;
import org.apache.spark.TaskFailedReason;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.AccumulableInfo;
import org.apache.spark.scheduler.JobFailed;
import org.apache.spark.scheduler.SparkListener;
import org.apache.spark.scheduler.SparkListenerApplicationEnd;
import org.apache.spark.scheduler.SparkListenerApplicationStart;
import org.apache.spark.scheduler.SparkListenerEvent;
import org.apache.spark.scheduler.SparkListenerExecutorAdded;
import org.apache.spark.scheduler.SparkListenerExecutorMetricsUpdate;
import org.apache.spark.scheduler.SparkListenerExecutorRemoved;
import org.apache.spark.scheduler.SparkListenerInterface;
import org.apache.spark.scheduler.SparkListenerJobEnd;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.SparkListenerStageCompleted;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import org.apache.spark.scheduler.SparkListenerTaskEnd;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.sql.execution.SQLExecution;
import org.apache.spark.sql.execution.SparkPlanInfo;
import org.apache.spark.sql.execution.metric.SQLMetricInfo;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionEnd;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionStart;
import org.apache.spark.sql.streaming.SourceProgress;
import org.apache.spark.sql.streaming.StateOperatorProgress;
import org.apache.spark.sql.streaming.StreamingQueryListener;
import org.apache.spark.sql.streaming.StreamingQueryProgress;
import org.apache.spark.util.AccumulatorV2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scala.Option;
import scala.Tuple2;
import scala.collection.JavaConverters;

/**
 * Implementation of the SparkListener {@link SparkListener} to generate spans from the execution of
 * a spark application.
 *
 * <p>All the callbacks are called inside the spark driver and in the same thread, but since some
 * methods (like finishApplication) are called from the instrumentation advice, thread-safety is
 * still needed
 */
public abstract class AbstractDatadogSparkListener extends SparkListener {
  private static final Logger log = LoggerFactory.getLogger(AbstractDatadogSparkListener.class);
  protected static final ObjectMapper objectMapper = new ObjectMapper();
  public static volatile AbstractDatadogSparkListener listener = null;

  public static volatile boolean finishTraceOnApplicationEnd = true;
  public static volatile boolean isPysparkShell = false;

  private final int MAX_COLLECTION_SIZE = 5000;
  private final int MAX_ACCUMULATOR_SIZE = 50000;
  private final String RUNTIME_TAGS_PREFIX = "spark.datadog.tags.";
  private static final String AGENT_OL_ENDPOINT = "openlineage/api/v1/lineage";
  private static final int OL_CIRCUIT_BREAKER_TIMEOUT_IN_SECONDS = 60;
  private static final long MIN_STALE_RUN_MS = 3_600_000L;

  /** Spark Connect's inactive-session timeout (Spark 4.0+; 3.5 uses a fixed hour). */
  // Package-private for tests
  static final String CONNECT_SESSION_TIMEOUT =
      "spark.connect.session.manager.defaultSessionTimeout";

  /** Spark's default for {@link #CONNECT_SESSION_TIMEOUT}, and Spark 3.5's fixed timeout. */
  private static final long DEFAULT_CONNECT_SESSION_TIMEOUT_MS = 3_600_000L;

  /** The least time without activity before the sweep closes a Connect session. */
  private static final long MIN_CONNECT_SESSION_STALE_MS = 24 * 3_600_000L;

  volatile SparkListenerInterface openLineageSparkListener = null;
  public volatile SparkConf openLineageSparkConf = null;

  private final SparkConf sparkConf;
  private final String sparkVersion;
  private final String appId;
  private final String serializer;

  private final AgentTracer.TracerAPI tracer;

  // Reserves the application trace identity without materializing its span.
  private final PredeterminedTraceIdContext predeterminedTraceIdContext;
  private final boolean spanLinksEnabled;

  /** One {@code spark.application} per Databricks task run: span links requested on Databricks. */
  private final boolean databricksTaskRunsEnabled;

  private final long databricksTaskIdleTimeoutMs;
  private final IdGenerationStrategy idGenerationStrategy;
  private final TimeSource timeSource;

  private AgentSpan applicationSpan;
  private SparkListenerApplicationStart applicationStart;

  /**
   * The application-level tag writes, kept in order with repeats: the span builder replays its
   * writes in order, and tag interceptors such as split-by-tags act on each one. They depend only
   * on the SparkConf copy, the tracer config and {@link #applicationStart}, so a Databricks driver
   * computes them once per start event instead of for every task run.
   */
  private List<Map.Entry<String, String>> applicationTags;

  /** The {@link #applicationStart} that {@link #applicationTags} was computed for. */
  private SparkListenerApplicationStart applicationTagsStart;

  private final HashMap<String, AgentSpan> streamingBatchSpans = new HashMap<>();
  // Per-SQL-execution maps (also sqlMetrics, sqlQueries, sqlPlans, sqlToDatabricksTaskRun) drop
  // their oldest entry at the cap: a lost SQLExecutionEnd would otherwise keep its entries forever.
  private final RemoveEldestHashMap<Long, AgentSpan> sqlSpans =
      new RemoveEldestHashMap<>(MAX_COLLECTION_SIZE);
  private final HashMap<Integer, AgentSpan> jobSpans = new HashMap<>();
  private final HashMap<Long, AgentSpan> stageSpans = new HashMap<>();

  private final HashMap<Integer, Integer> stageToJob = new HashMap<>();
  private final HashMap<Long, Properties> stageProperties = new HashMap<>();

  private final HashMap<String, SparkAggregatedTaskMetrics> streamingBatchMetrics = new HashMap<>();
  private final RemoveEldestHashMap<Long, SparkAggregatedTaskMetrics> sqlMetrics =
      new RemoveEldestHashMap<>(MAX_COLLECTION_SIZE);
  private final HashMap<Integer, SparkAggregatedTaskMetrics> jobMetrics = new HashMap<>();
  private final HashMap<Long, SparkAggregatedTaskMetrics> stageMetrics = new HashMap<>();

  private final HashMap<UUID, StreamingQueryListener.QueryStartedEvent> streamingQueries =
      new HashMap<>();
  private final RemoveEldestHashMap<Long, SparkListenerSQLExecutionStart> sqlQueries =
      new RemoveEldestHashMap<>(MAX_COLLECTION_SIZE);
  protected final RemoveEldestHashMap<Long, SparkPlanInfo> sqlPlans =
      new RemoveEldestHashMap<>(MAX_COLLECTION_SIZE);
  private final HashMap<String, SparkListenerExecutorAdded> liveExecutors = new HashMap<>();

  private final Map<Long, Integer> accumulatorToStageID = new HashMap<>();

  private volatile boolean isStreamingJob = false;
  private final boolean isRunningOnDatabricks;
  private final String databricksClusterName;
  private final String databricksServiceName;
  private final String sparkServiceName;

  private final SparkApplicationRollup applicationRollup = new SparkApplicationRollup(0);
  private int jobCount = 0;
  private int currentExecutorCount = 0;
  private long availableExecutorTime = 0;

  /** Open Databricks task runs, oldest first. */
  private final LinkedHashMap<DatabricksTaskRunKey, DatabricksTaskRun> databricksTaskRuns =
      new LinkedHashMap<>();

  /** Open Spark job ID to its task run. */
  private final HashMap<Integer, DatabricksTaskRun> jobToDatabricksTaskRun = new HashMap<>();

  /** The run that owns each open stage attempt, recorded when its span is parented. */
  private final HashMap<Long, DatabricksTaskRun> stageToDatabricksTaskRun = new HashMap<>();

  /** Open SQL execution ID to its task run, from the execution's first job; bounded as above. */
  private final RemoveEldestHashMap<Long, DatabricksTaskRun> sqlToDatabricksTaskRun =
      new RemoveEldestHashMap<>(MAX_COLLECTION_SIZE);

  /** Keys of closed task runs; their later jobs are late and keep the legacy parenting. */
  private final RemoveEldestHashMap<DatabricksTaskRunKey, Boolean> closedDatabricksTaskRuns =
      new RemoveEldestHashMap<>(MAX_COLLECTION_SIZE);

  /**
   * Open Spark Connect sessions by session ID. A Connect server is one long-lived application
   * serving many client sessions, so each session gets its own {@code spark.application}.
   */
  private final HashMap<String, SparkConnectSession> connectSessions = new HashMap<>();

  /** Open Spark job ID to its Connect session. */
  private final HashMap<Integer, SparkConnectSession> jobToConnectSession = new HashMap<>();

  /**
   * True once a Spark Connect event has been seen, i.e. this is a Connect server. Volatile because
   * {@link #onExecutorMetricsUpdate} reads it without the lock.
   */
  private volatile boolean connectServer;

  /** True once the open-session cap has been reported. */
  private boolean connectSessionCapLogged;

  /**
   * How long a Connect session with no running stage can go without activity before the sweep
   * closes it, or -1 to never sweep. Spark posts {@code SessionClosed} when it expires a session,
   * so the sweep only catches close events that the listener bus dropped. Connect queries can run
   * for hours, and Spark counts RPCs that run no job as activity, so the sweep waits at least a
   * day, or twice Spark's session timeout if that is longer.
   */
  private final long connectSessionStaleAfterMs;

  // Listener-bus thread only
  private long lastSweepMs;

  private volatile boolean applicationEnded = false;

  public AbstractDatadogSparkListener(SparkConf sparkConf, String appId, String sparkVersion) {
    this(sparkConf, appId, sparkVersion, SystemTimeSource.INSTANCE);
  }

  // Package-private for tests
  AbstractDatadogSparkListener(
      SparkConf sparkConf, String appId, String sparkVersion, TimeSource timeSource) {
    tracer = AgentTracer.get();
    this.timeSource = timeSource;

    this.sparkConf = sparkConf;
    this.appId = appId;
    this.sparkVersion = sparkVersion;
    serializer = sparkConf.get("spark.serializer", "org.apache.spark.serializer.JavaSerializer");

    isRunningOnDatabricks = sparkConf.contains("spark.databricks.sparkContextId");
    databricksClusterName = sparkConf.get("spark.databricks.clusterUsageTags.clusterName", null);
    databricksServiceName = getDatabricksServiceName(sparkConf, databricksClusterName);
    sparkServiceName = getSparkServiceName(sparkConf, isRunningOnDatabricks);
    Config config = Config.get();
    boolean spanLinksRequested =
        config.isDataJobsSparkSpanLinksEnabled() || config.isDataJobsExperimentalFeaturesEnabled();
    // A shared Databricks driver runs many task runs, so Databricks gets one application root per
    // task run instead of a single independent application root.
    spanLinksEnabled = spanLinksRequested && !isRunningOnDatabricks;
    databricksTaskRunsEnabled = spanLinksRequested && isRunningOnDatabricks;
    idGenerationStrategy = config.getIdGenerationStrategy();
    databricksTaskIdleTimeoutMs =
        Math.max(1, config.getDataJobsSparkDatabricksTaskIdleTimeoutSeconds()) * 1000L;
    connectSessionStaleAfterMs = readConnectSessionStaleAfterMs(sparkConf);
    predeterminedTraceIdContext =
        new PredeterminedTraceIdContext(idGenerationStrategy.generateTraceId());

    // A JVM exiting with System.exit(code) bypasses the code that closes the application span, and
    // a Databricks job cluster is stopped before the idle close of its task runs. The tracer runs
    // its shutdown listeners before it flushes and closes its writer, so spans finished here are
    // still sent; a JVM shutdown hook of our own would race the tracer's and lose them. The exit
    // code is not known here.
    tracer.addShutdownListener(() -> {
      if (!applicationEnded) {
        log.info("Finishing application trace from tracer shutdown");
        finishApplication(System.currentTimeMillis(), null, 0, null);
      }
    });
  }

  public void setupOpenLineage(DDTraceId traceId) {
    log.debug("Setting up OpenLineage configuration with trace id {}", traceId);
    if (openLineageSparkListener != null) {
      openLineageSparkConf.set("spark.openlineage.transport.type", "composite");
      openLineageSparkConf.set("spark.openlineage.transport.continueOnFailure", "true");
      openLineageSparkConf.set("spark.openlineage.transport.transports.agent.type", "http");
      openLineageSparkConf.set(
          "spark.openlineage.transport.transports.agent.url", getAgentHttpUrl());
      openLineageSparkConf.set(
          "spark.openlineage.transport.transports.agent.endpoint", AGENT_OL_ENDPOINT);
      openLineageSparkConf.set("spark.openlineage.transport.transports.agent.compression", "gzip");
      String runTags =
          "_dd.trace_id:"
              + traceId.toString()
              + ";_dd.ol_intake.emit_spans:false;_dd.ol_service:"
              + getServiceForOpenLineage(sparkConf, isRunningOnDatabricks)
              + ";_dd.ol_intake.process_tags:"
              + ProcessTags.getTagsForSerialization()
              + ";_dd.ol_app_id:"
              + appId;
      // _dd.ol_env carries the run environment so the lineage-processor can use it
      // as the Spark application's UGP namespace, letting the OpenLineage-created
      // node and the tracer-only node (djm-span-processor) resolve to the same
      // entity_id. Omitted when env is unset so the consumer falls back to the
      // OpenLineage namespace.
      String olEnv = Config.get().getEnv();
      if (!olEnv.isEmpty()) {
        runTags += ";_dd.ol_env:" + olEnv;
      }
      openLineageSparkConf.set("spark.openlineage.run.tags", runTags);
      setupOpenLineageCircuitBreaker();
      return;
    }
    log.debug(
        "There is no OpenLineage Spark Listener in the context. Skipping setting tags. {}",
        openLineageSparkListener);
    log.debug(
        "There is no OpenLineage SparkConf in the context. Skipping setting tags. {}",
        openLineageSparkConf);
  }

  /** Resource name of the spark job. Provide an implementation based on a specific scala version */
  protected abstract String getSparkJobName(SparkListenerJobStart jobStart);

  /** Stage ids of the spark job. Provide an implementation based on a specific scala version */
  protected abstract ArrayList<Integer> getSparkJobStageIds(SparkListenerJobStart jobStart);

  /** Stage count of the spark job. Provide an implementation based on a specific scala version */
  protected abstract int getStageCount(SparkListenerJobStart jobStart);

  /** Children of a SparkPlanInfo. Provide an implementation based on a specific scala version */
  protected abstract Collection<SparkPlanInfo> getPlanInfoChildren(SparkPlanInfo info);

  /** Metrics of a SparkPlanInfo. Provide an implementation based on a specific scala version */
  protected abstract List<SQLMetricInfo> getPlanInfoMetrics(SparkPlanInfo info);

  /** Parent Ids of a Stage. Provide an implementation based on a specific scala version */
  protected abstract int[] getStageParentIds(StageInfo info);

  /**
   * All External Accumulators associated with a given task. Provide an implementation based on a
   * specific scala version
   */
  protected abstract List<AccumulatorV2> getExternalAccumulators(TaskMetrics metrics);

  /** Returns the forwarding identity without materializing the application span. */
  public DDTraceId getTraceIdForOpenLineage() {
    if (spanLinksEnabled) {
      return predeterminedTraceIdContext.getTraceId();
    }
    return OpenlineageParentContext.from(sparkConf)
        .map(context -> context.getTraceId())
        .orElse(predeterminedTraceIdContext.getTraceId());
  }

  @Override
  public synchronized void onApplicationStart(SparkListenerApplicationStart applicationStart) {
    this.applicationStart = applicationStart;

    if (openLineageSparkListener == null) {
      openLineageSparkListener =
          InstanceStore.of(SparkListenerInterface.class).get("openLineageListener");
      openLineageSparkConf = InstanceStore.of(SparkConf.class).get("openLineageSparkConf");
    }

    if (openLineageSparkListener != null) {
      setupOpenLineage(getTraceIdForOpenLineage());
    }
    notifyOl(x -> openLineageSparkListener.onApplicationStart(x), applicationStart);
  }

  private void initApplicationSpanIfNotInitialized() {
    if (applicationSpan != null) {
      return;
    }

    log.debug("Starting tracer application span.");

    AgentTracer.SpanBuilder builder = buildSparkSpan("spark.application", null);
    if (spanLinksEnabled) {
      builder.ignoreActiveSpan().asChildOf(predeterminedTraceIdContext);
    }

    if (applicationStart != null) {
      builder.withStartTimestamp(applicationStart.time() * 1000);
    }
    addApplicationTags(builder);

    Optional<OpenlineageParentContext> openlineageParentContext =
        openlineageParent(OpenlineageParentContext.from(sparkConf));
    if (openlineageParentContext.isPresent()) {
      captureOpenlineageContextIfPresent(builder, openlineageParentContext.get());
    } else if (!spanLinksEnabled) {
      builder.asChildOf(predeterminedTraceIdContext);
    }

    if (spanLinksEnabled) {
      EmrServerlessContext.from(sparkConf, appId)
          .ifPresent(context -> {
            builder.withLink(SpanLink.from(context));
            builder.withTag("emr_serverless.account_id", context.getAccountId());
            builder.withTag("emr_serverless.region", context.getRegion());
            builder.withTag("emr_serverless.application_id", context.getApplicationId());
            builder.withTag("emr_serverless.job_run_id", context.getJobRunId());
            builder.withTag("emr_serverless.attempt", context.getAttempt());
          });
    }

    applicationSpan = builder.start();
    setDataJobsSamplingPriority(applicationSpan);
    applicationSpan.setMeasured(true);
  }

  /** Adds the application-level tags, without a start timestamp or parent. */
  private void addApplicationTags(AgentTracer.SpanBuilder builder) {
    if (applicationTags == null || applicationTagsStart != applicationStart) {
      applicationTags = computeApplicationTags();
      applicationTagsStart = applicationStart;
    }
    for (Map.Entry<String, String> tag : applicationTags) {
      builder.withTag(tag.getKey(), tag.getValue());
    }
  }

  private List<Map.Entry<String, String>> computeApplicationTags() {
    List<Map.Entry<String, String>> tags = new ArrayList<>();
    if (applicationStart != null) {
      tags.add(tag("application_name", applicationStart.appName()));
      tags.add(
          tag(
              "djm.tags",
              Config.get().getGlobalTags().entrySet().stream()
                  .sorted(Map.Entry.comparingByKey())
                  .map(e -> e.getKey() + ":" + e.getValue())
                  .collect(Collectors.joining(","))));
      tags.add(tag("spark_user", applicationStart.sparkUser()));
      if (applicationStart.appAttemptId().isDefined()) {
        tags.add(tag("app_attempt_id", applicationStart.appAttemptId().get()));
      }
    }

    for (Map.Entry<String, String> entry : SparkConfAllowList.getRedactedSparkConf(sparkConf)) {
      tags.add(tag("config." + entry.getKey().replace(".", "_"), entry.getValue()));
    }
    tags.add(tag("config.spark_version", sparkVersion));
    tags.add(tag("config.spark_serializer", serializer));

    String stepId = EmrUtils.getEmrStepId();
    if (stepId != null) {
      tags.add(tag("emr_step_id", stepId));
    }
    String olAppName = sparkConf.get("spark.openlineage.appName", null);
    if (olAppName != null) {
      tags.add(tag("spark.openlineage.appName", olAppName));
    }
    return tags;
  }

  private static Map.Entry<String, String> tag(String key, String value) {
    return new AbstractMap.SimpleImmutableEntry<>(key, value);
  }

  private void captureOpenlineageContextIfPresent(
      AgentTracer.SpanBuilder builder, OpenlineageParentContext context) {
    if (spanLinksEnabled) {
      builder.withLink(SpanLink.from(context));
    } else {
      builder.asChildOf(context);
    }

    log.debug("Captured Openlineage context: {}, with trace_id: {}", context, context.getTraceId());

    builder.withTag("openlineage_parent_job_namespace", context.getParentJobNamespace());
    builder.withTag("openlineage_parent_job_name", context.getParentJobName());
    builder.withTag("openlineage_parent_run_id", context.getParentRunId());
    builder.withTag("openlineage_root_parent_job_namespace", context.getRootParentJobNamespace());
    builder.withTag("openlineage_root_parent_job_name", context.getRootParentJobName());
    builder.withTag("openlineage_root_parent_run_id", context.getRootParentRunId());
  }

  /**
   * Returns the OpenLineage parent to use for an application or Connect session span. With span
   * links enabled, only a complete, nonzero context suitable for an external link is kept.
   *
   * <p>The legacy parent factory intentionally keeps its historical validation behavior. The
   * enabled topology is stricter because a partial external context must never prevent the local
   * application root from being emitted or produce a zero-id link.
   */
  private Optional<OpenlineageParentContext> openlineageParent(
      Optional<OpenlineageParentContext> context) {
    if (!spanLinksEnabled) {
      return context;
    }
    // The factory already requires the other four keys
    return context.filter(c ->
        c.getRootParentJobNamespace() != null
            && c.getRootParentJobName() != null
            && c.getTraceId() != DDTraceId.ZERO
            && c.getSpanId() != 0);
  }

  /**
   * Called by SparkSqlFailureAdvice when a SQL call (e.g. SparkSession.sql()) throws an exception
   * during Catalyst analysis, before any Spark job is submitted. This ensures finishApplication()
   * has an error signal even when no job/stage/task events fire.
   */
  public synchronized void onSqlFailure(Throwable throwable) {
    // On a Connect server the failure belongs to a client session, which records it from
    // SparkListenerConnectOperationFailed; session jobs would never clear it from the server rollup
    if (applicationEnded || connectServer) {
      return;
    }
    applicationRollup.sqlFailed(throwable.getMessage(), stackTraceToString(throwable));
  }

  @Override
  public void onApplicationEnd(SparkListenerApplicationEnd applicationEnd) {
    // In YARN cluster mode SparkContext can stop before the Python driver exits. Wait for
    // ApplicationMaster.finish() to report the exit code instead of finishing successfully here.
    boolean finishOnApplicationEnd =
        finishTraceOnApplicationEnd
            && !("yarn".equals(sparkConf.get("spark.master", ""))
                && "cluster".equals(sparkConf.get("spark.submit.deployMode", "")));
    log.info(
        "Received spark application end event, finish trace on this event: {}",
        finishOnApplicationEnd);
    notifyOl(x -> openLineageSparkListener.onApplicationEnd(x), applicationEnd);

    if (finishOnApplicationEnd) {
      finishApplication(applicationEnd.time(), null, 0, null);
    }
  }

  // This function is called using reflection in SparkExitInstrumentation, make sure to update if
  // the signature of this function is changed
  public synchronized void finishApplication(
      long time, Throwable throwable, int exitCode, String msg) {
    log.info("Finishing spark application trace");

    if (applicationEnded) {
      return;
    }
    applicationEnded = true;

    if (databricksTaskRunsEnabled && !databricksTaskRuns.isEmpty()) {
      for (DatabricksTaskRun run : new ArrayList<>(databricksTaskRuns.values())) {
        closeRun(run, "shutdown");
      }
      // The flush below is not reached on Databricks
      tracer.flush();
    }

    if (!connectSessions.isEmpty()) {
      // A driver failure also fails the sessions it ends, as the server span may not be sent
      Predicate<AgentSpan> driverFailure =
          span -> applyDriverFailure(span, throwable, exitCode, msg);
      for (SparkConnectSession session : new ArrayList<>(connectSessions.values())) {
        closeConnectSession(session, time, "shutdown", driverFailure);
      }
      // The flush below is not reached when every job belonged to a session
      tracer.flush();
    }

    if ((applicationSpan == null && jobCount > 0) || isRunningOnDatabricks) {
      // If the application span is not initialized, but spark jobs have been executed, all those
      // spark jobs were databricks or streaming. In this case we don't send the application span
      return;
    }

    initApplicationSpanIfNotInitialized();

    if (!applyDriverFailure(applicationSpan, throwable, exitCode, msg)) {
      applicationRollup.applyFailure(applicationSpan);
    }

    applicationRollup.applyMetrics(applicationSpan);
    applicationSpan.setMetric(
        "spark.available_executor_time", computeCurrentAvailableExecutorTime(time));

    applicationSpan.finish(time * 1000);

    // write traces synchronously:
    // as soon as the application finishes, the JVM starts to shut down
    tracer.flush();
  }

  /**
   * Sets the driver's exception, otherwise its nonzero exit code, as the span's error.
   *
   * @return true iff an error was set
   */
  private boolean applyDriverFailure(
      AgentSpan span, Throwable throwable, int exitCode, String msg) {
    if (throwable != null) {
      span.addThrowable(throwable);
      return true;
    }
    if (exitCode != 0) {
      span.setError(true);
      span.setTag(DDTags.ERROR_TYPE, "Spark Application Failed with exit code " + exitCode);
      span.setTag(DDTags.ERROR_MSG, getErrorMessageWithoutStackTrace(msg));
      span.setTag(DDTags.ERROR_STACK, msg);
      return true;
    }
    return false;
  }

  private AgentSpan getOrCreateStreamingBatchSpan(
      String batchKey, Long timeMs, Properties jobProperties) {
    AgentSpan batchSpan = streamingBatchSpans.get(batchKey);
    if (batchSpan != null) {
      return batchSpan;
    }

    AgentTracer.SpanBuilder builder =
        buildSparkSpan("spark.streaming_batch", jobProperties).withStartTimestamp(timeMs * 1000);

    // Streaming spans will always be the root span, capturing job parameters on those
    captureJobParameters(builder, jobProperties);

    if (isRunningOnDatabricks) {
      addDatabricksSpecificTags(builder, jobProperties, false);
    }

    batchSpan = builder.start();
    setDataJobsSamplingPriority(batchSpan);
    streamingBatchSpans.put(batchKey, batchSpan);
    return batchSpan;
  }

  private void addDatabricksSpecificTags(
      AgentTracer.SpanBuilder builder, Properties properties, boolean withParentContext) {
    // Databricks has no application span. Adding the parameters to the top level spark span
    captureJobParameters(builder, properties);

    if (properties != null) {
      String databricksJobId = getDatabricksJobId(properties);
      String databricksJobRunId = getDatabricksJobRunId(properties, databricksClusterName);
      String databricksTaskRunId = getDatabricksTaskRunId(properties, databricksJobRunId);

      // ids to link those spans to databricks job/task traces
      addDatabricksIdTags(builder, databricksJobId, databricksJobRunId, databricksTaskRunId);

      AgentSpanContext parentContext =
          new DatabricksParentContext(
              databricksJobId,
              databricksJobRunId,
              databricksTaskRunId,
              getDatabricksJobRunAttempt(properties));

      if (parentContext.getTraceId() != DDTraceId.ZERO) {
        if (withParentContext) {
          builder.asChildOf(parentContext);
        } else {
          builder.withLink(SpanLink.from(parentContext));
        }
      }
    }
  }

  private static void addDatabricksIdTags(
      AgentTracer.SpanBuilder builder, String jobId, String jobRunId, String taskRunId) {
    builder.withTag("databricks_job_id", jobId);
    builder.withTag("databricks_job_run_id", jobRunId);
    builder.withTag("databricks_task_run_id", taskRunId);
  }

  /** Tags a task run's child and parents it to the run's {@code spark.application}. */
  private void addDatabricksTaskRunParent(
      AgentTracer.SpanBuilder builder, Properties properties, DatabricksTaskRun run) {
    captureJobParameters(builder, properties);
    addDatabricksIdTags(builder, run.key.jobId, run.key.jobRunId, run.key.taskRunId);
    builder.asChildOf(run.spanContext);
  }

  /** Returns the job's task run key, or null when its job ID or task run ID is missing. */
  private DatabricksTaskRunKey resolveDatabricksTaskRunKey(Properties properties) {
    if (properties == null) {
      return null;
    }
    String jobId = getDatabricksJobId(properties);
    String jobRunId = getDatabricksJobRunId(properties, databricksClusterName);
    String taskRunId = getDatabricksTaskRunId(properties, jobRunId);
    if (jobId == null || taskRunId == null) {
      return null;
    }
    return new DatabricksTaskRunKey(
        jobId, jobRunId, getDatabricksJobRunAttempt(properties), taskRunId);
  }

  private AgentSpan getOrCreateSqlSpan(
      long sqlExecutionId,
      String batchKey,
      Properties jobProperties,
      DatabricksTaskRun run,
      boolean lateToTaskRun,
      SparkConnectSession connectSession) {
    AgentSpan span = sqlSpans.get(sqlExecutionId);
    if (span != null) {
      return span;
    }

    SparkListenerSQLExecutionStart queryStart = sqlQueries.get(sqlExecutionId);
    if (queryStart == null) {
      return null;
    }

    AgentTracer.SpanBuilder spanBuilder =
        buildSparkSpan("spark.sql", jobProperties)
            .withStartTimestamp(queryStart.time() * 1000)
            .withTag("query_id", sqlExecutionId)
            .withTag("description", queryStart.description())
            .withTag("details", queryStart.details())
            .withTag(DDTags.RESOURCE_NAME, queryStart.description());

    if (batchKey != null) {
      AgentSpan batchSpan =
          getOrCreateStreamingBatchSpan(batchKey, queryStart.time(), jobProperties);
      spanBuilder.asChildOf(batchSpan.spanContext());
    } else if (run != null) {
      sqlToDatabricksTaskRun.put(sqlExecutionId, run);
      run.extendStart(queryStart.time());
      addDatabricksTaskRunParent(spanBuilder, jobProperties, run);
    } else if (isRunningOnDatabricks) {
      addDatabricksSpecificTags(spanBuilder, jobProperties, true);
      if (lateToTaskRun) {
        spanBuilder.withTag("_dd.spark.late_to_task_run", true);
      }
    } else if (connectSession != null) {
      spanBuilder.asChildOf(connectSession.spanContext());
    } else {
      initApplicationSpanIfNotInitialized();
      spanBuilder.asChildOf(applicationSpan.spanContext());
    }

    AgentSpan sqlSpan = spanBuilder.start();
    setDataJobsSamplingPriority(sqlSpan);
    sqlSpans.put(sqlExecutionId, sqlSpan);
    return sqlSpan;
  }

  @Override
  public synchronized void onJobStart(SparkListenerJobStart jobStart) {
    jobCount++;
    if (jobSpans.size() > MAX_COLLECTION_SIZE) {
      return;
    }
    Properties props = jobStart.properties();
    String batchKey = getStreamingBatchKey(props);
    DatabricksTaskRun run = null;
    boolean lateToTaskRun = false;
    if (databricksTaskRunsEnabled) {
      if (batchKey == null) {
        DatabricksTaskRunKey key = resolveDatabricksTaskRunKey(props);
        if (key != null) {
          if (closedDatabricksTaskRuns.containsKey(key)) {
            lateToTaskRun = true;
          } else if (!applicationEnded) {
            // After finishApplication no sweep runs, so a run opened then would never close
            run = getOrOpenDatabricksTaskRun(key, props, jobStart.time());
            // Concurrent jobs of one run can reach the bus slightly out of time order
            run.extendStart(jobStart.time());
            run.touch(jobStart.time());
            jobToDatabricksTaskRun.put(jobStart.jobId(), run);
          }
        }
      }
    }
    SparkConnectSession connectSession = null;
    // After finishApplication a session opened here would never be emitted
    if (!isRunningOnDatabricks && batchKey == null && !applicationEnded) {
      connectSession = getConnectSession(props, jobStart.time());
      if (connectSession != null) {
        jobToConnectSession.put(jobStart.jobId(), connectSession);
      }
    }

    AgentTracer.SpanBuilder jobSpanBuilder =
        buildSparkSpan("spark.job", props)
            .withStartTimestamp(jobStart.time() * 1000)
            .withTag("job_id", jobStart.jobId())
            .withTag("stage_count", getStageCount(jobStart))
            .withTag("config.spark_serializer", serializer);

    Long sqlExecutionId = getSqlExecutionId(props);
    AgentSpan sqlSpan = null;

    if (sqlExecutionId != null) {
      sqlSpan =
          getOrCreateSqlSpan(sqlExecutionId, batchKey, props, run, lateToTaskRun, connectSession);
    }

    /*-
     * The spark.job span hierarchy depends on the setup:
     *
     * spark.application | spark.streaming_batch | databricks.task depending on the environment where spark is running
     *               \          |                   /
     *                    [spark.sql] optional, only present if using spark-sql
     *                          |
     *                      spark.job
     *
     * On Databricks with span links enabled, spark.application is the task run's own root. On a
     * Spark Connect server, it is the job's session's own root.
     */
    if (sqlSpan != null) {
      jobSpanBuilder.asChildOf(sqlSpan.spanContext());
    } else if (batchKey != null) {
      isStreamingJob = true;
      AgentSpan batchSpan = getOrCreateStreamingBatchSpan(batchKey, jobStart.time(), props);
      jobSpanBuilder.asChildOf(batchSpan.spanContext());
    } else if (run != null) {
      addDatabricksTaskRunParent(jobSpanBuilder, props, run);
    } else if (isRunningOnDatabricks) {
      addDatabricksSpecificTags(jobSpanBuilder, props, true);
    } else if (connectSession != null) {
      jobSpanBuilder.asChildOf(connectSession.spanContext());
    } else {
      // In non-databricks, non-streaming env, the spark application is the local root span
      initApplicationSpanIfNotInitialized();
      jobSpanBuilder.asChildOf(applicationSpan.spanContext());
    }
    if (lateToTaskRun) {
      jobSpanBuilder.withTag("_dd.spark.late_to_task_run", true);
    }

    jobSpanBuilder.withTag(DDTags.RESOURCE_NAME, getSparkJobName(jobStart));

    AgentSpan jobSpan = jobSpanBuilder.start();
    setDataJobsSamplingPriority(jobSpan);
    jobSpan.setMeasured(true);

    for (int stageId : getSparkJobStageIds(jobStart)) {
      stageToJob.put(stageId, jobStart.jobId());
    }
    jobSpans.put(jobStart.jobId(), jobSpan);
    notifyOl(x -> openLineageSparkListener.onJobStart(x), jobStart);
  }

  @Override
  public synchronized void onJobEnd(SparkListenerJobEnd jobEnd) {
    DatabricksTaskRun run = jobToDatabricksTaskRun.remove(jobEnd.jobId());
    SparkConnectSession connectSession = jobToConnectSession.remove(jobEnd.jobId());
    if (connectSession != null) {
      connectSession.touch(jobEnd.time());
    }
    if (databricksTaskRunsEnabled) {
      if (run != null) {
        run.touch(jobEnd.time());
      }
    }

    AgentSpan jobSpan = jobSpans.remove(jobEnd.jobId());
    if (jobSpan == null) {
      if (databricksTaskRunsEnabled) {
        maybeSweep();
      }
      return;
    }

    SparkApplicationRollup rollup = applicationRollupFor(run, connectSession);
    if (jobEnd.jobResult() instanceof JobFailed) {
      JobFailed jobFailed = (JobFailed) jobEnd.jobResult();
      Exception exception = jobFailed.exception();

      String errorMessage = getErrorMessageWithoutStackTrace(exception.getMessage());
      String errorStackTrace = stackTraceToString(exception);

      jobSpan.setError(true);
      jobSpan.setErrorMessage(errorMessage);
      jobSpan.setTag(DDTags.ERROR_STACK, errorStackTrace);
      jobSpan.setTag(DDTags.ERROR_TYPE, "Spark Job Failed");

      // Only propagates the error to the application if it is not a cancellation
      rollup.jobEnded(true, errorMessage, errorStackTrace);
    } else {
      rollup.jobEnded(false, null, null);
    }

    SparkAggregatedTaskMetrics metrics = jobMetrics.remove(jobEnd.jobId());
    if (metrics != null) {
      metrics.setSpanMetrics(jobSpan);
    }
    notifyOl(x -> openLineageSparkListener.onJobEnd(x), jobEnd);

    jobSpan.finish(jobEnd.time() * 1000);

    if (databricksTaskRunsEnabled) {
      maybeSweep();
    }
  }

  @Override
  public synchronized void onStageSubmitted(SparkListenerStageSubmitted stageSubmitted) {
    if (stageSpans.size() > MAX_COLLECTION_SIZE) {
      return;
    }

    int stageId = stageSubmitted.stageInfo().stageId();
    int stageAttemptId = stageSubmitted.stageInfo().attemptNumber();

    Integer jobId = stageToJob.get(stageId);
    if (jobId == null) {
      return;
    }

    AgentSpan jobSpan = jobSpans.get(jobId);
    if (jobSpan == null) {
      return;
    }

    long submissionTimeMs;
    if (stageSubmitted.stageInfo().submissionTime().isDefined()) {
      submissionTimeMs = (long) stageSubmitted.stageInfo().submissionTime().get();
    } else {
      submissionTimeMs = System.currentTimeMillis();
    }

    long stageSpanKey = stageSpanKey(stageId, stageAttemptId);
    stageMetrics.put(
        stageSpanKey,
        new SparkAggregatedTaskMetrics(computeCurrentAvailableExecutorTime(submissionTimeMs)));
    stageProperties.put(stageSpanKey, stageSubmitted.properties());

    AgentSpan stageSpan =
        buildSparkSpan("spark.stage", stageSubmitted.properties())
            .asChildOf(jobSpan.spanContext())
            .withStartTimestamp(submissionTimeMs * 1000)
            .withTag("stage_id", stageId)
            .withTag(
                "parent_stage_ids", Arrays.toString(getStageParentIds(stageSubmitted.stageInfo())))
            .withTag("task_count", stageSubmitted.stageInfo().numTasks())
            .withTag("attempt_id", stageAttemptId)
            .withTag("config.spark_serializer", serializer)
            .withTag(DDTags.RESOURCE_NAME, stageSubmitted.stageInfo().name())
            .start();

    setDataJobsSamplingPriority(stageSpan);
    stageSpan.setMeasured(true);

    stageSpans.put(stageSpanKey, stageSpan);
    SparkConnectSession connectSession = jobToConnectSession.get(jobId);
    if (connectSession != null) {
      connectSession.touch(submissionTimeMs);
    }
    if (databricksTaskRunsEnabled) {
      DatabricksTaskRun run = jobToDatabricksTaskRun.get(jobId);
      if (run != null) {
        stageToDatabricksTaskRun.put(stageSpanKey, run);
      }
    }
  }

  @Override
  public synchronized void onStageCompleted(SparkListenerStageCompleted stageCompleted) {
    StageInfo stageInfo = stageCompleted.stageInfo();
    int stageId = stageInfo.stageId();
    int stageAttemptId = stageInfo.attemptNumber();

    Integer jobId = stageToJob.get(stageId);
    if (jobId == null) {
      return;
    }

    long stageSpanKey = stageSpanKey(stageId, stageAttemptId);
    AgentSpan span = stageSpans.remove(stageSpanKey);
    DatabricksTaskRun run = stageToDatabricksTaskRun.remove(stageSpanKey);
    if (run == null && databricksTaskRunsEnabled) {
      // No recorded owner: it closed first (or never had a run), so credit the job now holding it
      run = jobToDatabricksTaskRun.get(jobId);
    }
    if (span == null) {
      return;
    }

    span.setTag("details", stageCompleted.stageInfo().details());
    if (stageInfo.failureReason().isDefined()) {
      span.setError(true);
      span.setErrorMessage(getErrorMessageWithoutStackTrace(stageInfo.failureReason().get()));
      span.setTag(DDTags.ERROR_STACK, stageInfo.failureReason().get());
      span.setTag(DDTags.ERROR_TYPE, "Spark Stage Failed");
    }

    long completionTimeMs;
    if (stageCompleted.stageInfo().completionTime().isDefined()) {
      completionTimeMs = (long) stageCompleted.stageInfo().completionTime().get();
    } else {
      completionTimeMs = System.currentTimeMillis();
    }

    if (run != null) {
      run.touch(completionTimeMs);
    }
    // Stage progress keeps a long-running job's session from looking idle to the sweep
    SparkConnectSession connectSession = jobToConnectSession.get(jobId);
    if (connectSession != null) {
      connectSession.touch(completionTimeMs);
    }

    long currentAvailableExecutorTime = computeCurrentAvailableExecutorTime(completionTimeMs);
    for (SparkAggregatedTaskMetrics metric : stageMetrics.values()) {
      metric.allocateAvailableExecutorTime(currentAvailableExecutorTime);
    }

    for (AccumulableInfo info :
        JavaConverters.asJavaCollection(stageInfo.accumulables().values())) {
      accumulatorToStageID.put(info.id(), stageId);
    }

    Properties prop = stageProperties.remove(stageSpanKey);
    Long sqlExecutionId = getSqlExecutionId(prop);

    SparkAggregatedTaskMetrics stageMetric = stageMetrics.remove(stageSpanKey);
    if (stageMetric != null) {
      stageMetric.computeSkew();
      stageMetric.setSpanMetrics(span);
      applicationRollupFor(run, jobToConnectSession.get(jobId)).stageCompleted(stageMetric);

      jobMetrics
          .computeIfAbsent(jobId, k -> new SparkAggregatedTaskMetrics())
          .accumulateStageMetrics(stageMetric);

      String batchKey = getStreamingBatchKey(prop);
      if (batchKey != null) {
        streamingBatchMetrics
            .computeIfAbsent(batchKey, k -> new SparkAggregatedTaskMetrics())
            .accumulateStageMetrics(stageMetric);
      }

      if (sqlExecutionId != null) {
        sqlMetrics
            .computeIfAbsent(sqlExecutionId, k -> new SparkAggregatedTaskMetrics())
            .accumulateStageMetrics(stageMetric);
      }
    }

    SparkPlanInfo sqlPlan = sqlPlans.get(sqlExecutionId);
    if (sqlPlan != null) {
      SparkSQLUtils.addSQLPlanToStageSpan(
          span, sqlPlan, accumulatorToStageID, stageMetric, stageId);
    }

    span.finish(completionTimeMs * 1000);
  }

  @Override
  public void onTaskEnd(SparkListenerTaskEnd taskEnd) {
    int stageId = taskEnd.stageId();
    int stageAttemptId = taskEnd.stageAttemptId();
    long stageSpanKey = stageSpanKey(stageId, stageAttemptId);

    SparkAggregatedTaskMetrics stageMetric = stageMetrics.get(stageSpanKey);
    if (stageMetric != null) {
      // Not happy that we have to extract external accumulators here, but needed as we're dealing
      // with Seq which varies across Scala versions
      stageMetric.addTaskMetrics(taskEnd, getExternalAccumulators(taskEnd.taskMetrics()));
    }

    if (taskEnd.taskMetrics() != null) {
      // Record the runtime in each active stage in order to allocate the available executor time
      long taskRunTime = SparkAggregatedTaskMetrics.computeTaskRunTime(taskEnd.taskMetrics());
      for (SparkAggregatedTaskMetrics aggMetrics : stageMetrics.values()) {
        aggMetrics.recordTotalTaskRunTime(taskRunTime);
      }
    }

    // OpenLineage call should be prior to method return statements
    notifyOl(x -> openLineageSparkListener.onTaskEnd(x), taskEnd);

    // Only sending failing tasks
    if (!(taskEnd.reason() instanceof TaskFailedReason)) {
      return;
    }

    // Only sending tasks that can lead to failure
    TaskFailedReason reason = (TaskFailedReason) taskEnd.reason();
    if (!reason.countTowardsTaskFailures()) {
      return;
    }

    AgentSpan stageSpan = stageSpans.get(stageSpanKey);
    if (stageSpan == null) {
      return;
    }

    Properties props = stageProperties.get(stageSpanKey);
    sendTaskSpan(stageSpan, taskEnd, props);
  }

  public static boolean classIsLoadable(String className) {
    try {
      Class.forName(
          className,
          false,
          Optional.ofNullable(Thread.currentThread().getContextClassLoader())
              .orElse(SparkConf.class.getClassLoader()));
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  private void sendTaskSpan(
      AgentSpan stageSpan, SparkListenerTaskEnd taskEnd, Properties properties) {
    AgentSpan taskSpan =
        buildSparkSpan("spark.task", properties)
            .asChildOf(stageSpan.spanContext())
            .withStartTimestamp(taskEnd.taskInfo().launchTime() * 1000)
            .withTag("task_id", taskEnd.taskInfo().taskId())
            .withTag("task_attempt_id", taskEnd.taskInfo().attemptNumber())
            .withTag("task_type", taskEnd.taskType())
            .withTag("stage_id", taskEnd.stageId())
            .withTag("stage_attempt_id", taskEnd.stageAttemptId())
            .withTag("executor_id", taskEnd.taskInfo().executorId())
            .withTag("host", taskEnd.taskInfo().host())
            .withTag("task_locality", taskEnd.taskInfo().taskLocality().toString())
            .withTag("speculative", taskEnd.taskInfo().speculative())
            .withTag("status", taskEnd.taskInfo().status())
            .start();

    if (taskEnd.reason() instanceof TaskFailedReason) {
      TaskFailedReason reason = (TaskFailedReason) taskEnd.reason();

      taskSpan.setError(true);
      taskSpan.setTag(DDTags.ERROR_TYPE, "Spark Task Failed");

      if (reason instanceof ExceptionFailure) {
        ExceptionFailure exceptionFailure = (ExceptionFailure) reason;

        taskSpan.setErrorMessage(
            Strings.format("%s: %s", exceptionFailure.className(), exceptionFailure.description()));
        taskSpan.setTag(DDTags.ERROR_STACK, exceptionFailure.fullStackTrace());
      } else {
        taskSpan.setErrorMessage(reason.toErrorString());
      }

      taskSpan.setTag("count_towards_task_failures", reason.countTowardsTaskFailures());
    }

    setDataJobsSamplingPriority(taskSpan);
    taskSpan.finish(taskEnd.taskInfo().finishTime() * 1000);
  }

  @Override
  public synchronized void onExecutorAdded(SparkListenerExecutorAdded executorAdded) {
    currentExecutorCount += 1;
    applicationRollup.observeExecutorCount(currentExecutorCount);
    if (databricksTaskRunsEnabled) {
      for (DatabricksTaskRun run : databricksTaskRuns.values()) {
        run.rollup.observeExecutorCount(currentExecutorCount);
      }
    }
    for (SparkConnectSession session : connectSessions.values()) {
      session.rollup.observeExecutorCount(currentExecutorCount);
    }

    if (liveExecutors.size() <= MAX_COLLECTION_SIZE) {
      liveExecutors.put(executorAdded.executorId(), executorAdded);
    }
  }

  @Override
  public synchronized void onExecutorRemoved(SparkListenerExecutorRemoved executorRemoved) {
    currentExecutorCount -= 1;

    SparkListenerExecutorAdded executor = liveExecutors.remove(executorRemoved.executorId());
    if (executor != null) {
      availableExecutorTime +=
          (executorRemoved.time() - executor.time()) * executor.executorInfo().totalCores();
    }
  }

  @Override
  public void onExecutorMetricsUpdate(SparkListenerExecutorMetricsUpdate executorMetricsUpdate) {
    // Driver heartbeats carry no timestamp; they only drive the idle sweep
    if (databricksTaskRunsEnabled || connectServer) {
      maybeSweep();
    }
  }

  /** Returns the key's open task run, opening it (and evicting the oldest at the cap) if needed. */
  private DatabricksTaskRun getOrOpenDatabricksTaskRun(
      DatabricksTaskRunKey key, Properties properties, long firstActivityMs) {
    DatabricksTaskRun run = databricksTaskRuns.get(key);
    if (run != null) {
      return run;
    }
    if (databricksTaskRuns.size() >= MAX_COLLECTION_SIZE) {
      closeRun(databricksTaskRuns.values().iterator().next(), "evicted");
    }
    run =
        new DatabricksTaskRun(
            key,
            key.toParentContext(),
            idGenerationStrategy.generateTraceId(),
            idGenerationStrategy.generateSpanId(),
            properties,
            firstActivityMs,
            currentExecutorCount);
    databricksTaskRuns.put(key, run);
    return run;
  }

  private long sweepIntervalMs() {
    return Math.min(10_000L, databricksTaskIdleTimeoutMs / 4);
  }

  /**
   * Sweeps idle task runs and stale Connect sessions at most once per interval (bus thread only).
   */
  private void maybeSweep() {
    long now = timeSource.getCurrentTimeMillis();
    if (now - lastSweepMs < sweepIntervalMs()) {
      return;
    }
    lastSweepMs = now;
    sweepIdleDatabricksTaskRuns(now);
    sweepStaleConnectSessions(now);
  }

  /**
   * Closes Connect sessions whose close event was lost: no running stage and no activity for {@link
   * #connectSessionStaleAfterMs}. A session with running jobs but no open stage is closed too, in
   * case its job end events were lost as well. A later job of a swept session starts a new session
   * span.
   */
  // Package-private for tests
  synchronized void sweepStaleConnectSessions(long wallNowMs) {
    if (applicationEnded || connectSessions.isEmpty() || connectSessionStaleAfterMs < 0) {
      return;
    }
    Set<Integer> jobsWithOpenStage = new HashSet<>();
    for (long stageSpanKey : stageSpans.keySet()) {
      Integer jobId = stageToJob.get(stageIdOf(stageSpanKey));
      if (jobId != null) {
        jobsWithOpenStage.add(jobId);
      }
    }
    // SparkConnectSession does not override equals, so this set compares by identity
    Set<SparkConnectSession> withOpenStage = new HashSet<>();
    for (Map.Entry<Integer, SparkConnectSession> job : jobToConnectSession.entrySet()) {
      if (jobsWithOpenStage.contains(job.getKey())) {
        withOpenStage.add(job.getValue());
      }
    }

    List<SparkConnectSession> stale = new ArrayList<>();
    for (SparkConnectSession session : connectSessions.values()) {
      long idleForMs = wallNowMs - session.lastActivityMs();
      if (!withOpenStage.contains(session) && idleForMs >= connectSessionStaleAfterMs) {
        stale.add(session);
      }
    }
    for (SparkConnectSession session : stale) {
      closeConnectSession(session, session.lastActivityMs(), "stale");
      jobToConnectSession.values().removeIf(s -> s == session);
    }
  }

  /**
   * Twice Spark Connect's session timeout but at least {@link #MIN_CONNECT_SESSION_STALE_MS}, or -1
   * if sessions never expire.
   */
  private static long readConnectSessionStaleAfterMs(SparkConf sparkConf) {
    long timeoutMs;
    try {
      timeoutMs =
          sparkConf.getTimeAsMs(CONNECT_SESSION_TIMEOUT, DEFAULT_CONNECT_SESSION_TIMEOUT_MS + "ms");
    } catch (RuntimeException e) {
      log.debug(
          "Invalid {}; using {} ms",
          CONNECT_SESSION_TIMEOUT,
          DEFAULT_CONNECT_SESSION_TIMEOUT_MS,
          e);
      timeoutMs = DEFAULT_CONNECT_SESSION_TIMEOUT_MS;
    }
    return timeoutMs < 0 ? -1 : Math.max(2 * timeoutMs, MIN_CONNECT_SESSION_STALE_MS);
  }

  /** Closes idle task runs, and stale ones whose end events were lost. */
  // Package-private for tests
  synchronized void sweepIdleDatabricksTaskRuns(long wallNowMs) {
    if (applicationEnded || databricksTaskRuns.isEmpty()) {
      return;
    }
    long timeout = databricksTaskIdleTimeoutMs;
    long staleAfter = Math.max(4 * timeout, MIN_STALE_RUN_MS);

    // DatabricksTaskRun does not override equals, so these sets compare by identity
    Set<DatabricksTaskRun> busy = new HashSet<>(jobToDatabricksTaskRun.values());
    busy.addAll(sqlToDatabricksTaskRun.values());
    Set<DatabricksTaskRun> withOpenStage = new HashSet<>(stageToDatabricksTaskRun.values());

    List<DatabricksTaskRun> idle = new ArrayList<>();
    List<DatabricksTaskRun> stale = new ArrayList<>();
    for (DatabricksTaskRun run : databricksTaskRuns.values()) {
      long idleForMs = wallNowMs - run.lastActivityMs();
      if (busy.contains(run)) {
        if (!withOpenStage.contains(run) && idleForMs >= staleAfter) {
          stale.add(run);
        }
      } else if (idleForMs >= timeout) {
        idle.add(run);
      }
    }
    for (DatabricksTaskRun run : idle) {
      closeRun(run, "idle");
    }
    for (DatabricksTaskRun run : stale) {
      closeRun(run, "stale");
    }
  }

  /** Emits the task run's {@code spark.application} span and tombstones its key. */
  private void closeRun(DatabricksTaskRun run, String reason) {
    log.debug("Closing Databricks task run {} ({})", run.key, reason);
    AgentTracer.SpanBuilder builder =
        buildSparkSpan("spark.application", run.firstJobProperties)
            // span ID 0: a root with the pre-allocated trace ID, whatever span is active
            .asChildOf(new PredeterminedTraceIdContext(run.traceId()))
            .withSpanId(run.spanId())
            .withLink(SpanLink.from(run.databricksContext))
            .withStartTimestamp(run.firstActivityMs() * 1000);
    addApplicationTags(builder);
    captureJobParameters(builder, run.firstJobProperties);
    addDatabricksIdTags(builder, run.key.jobId, run.key.jobRunId, run.key.taskRunId);

    finishScopedApplicationSpan(
        builder, run.rollup, null, "databricks_task_run", reason, run.lastActivityMs());

    closedDatabricksTaskRuns.put(run.key, Boolean.TRUE);
    databricksTaskRuns.remove(run.key);
    jobToDatabricksTaskRun.values().removeIf(r -> r == run);
    sqlToDatabricksTaskRun.values().removeIf(r -> r == run);
    stageToDatabricksTaskRun.values().removeIf(r -> r == run);
  }

  /** The rollup that a job's end and stage metrics count towards. */
  private SparkApplicationRollup applicationRollupFor(
      DatabricksTaskRun run, SparkConnectSession connectSession) {
    if (run != null) {
      return run.rollup;
    }
    return connectSession != null ? connectSession.rollup : applicationRollup;
  }

  private synchronized void onConnectEvent(SparkListenerEvent event) {
    if (!connectServer) {
      connectServer = true;
      // onSqlFailure runs on the query's thread, so a session's analysis failure can arrive before
      // the bus delivers the first Connect event; it belongs to that session, not the server
      applicationRollup.clearSqlFailure();
    }
    String eventName = event.getClass().getName();
    if (SparkConnectSession.SESSION_STARTED_EVENT.equals(eventName)) {
      String sessionId = readEventField(event, "sessionId");
      if (sessionId != null) {
        getOrAddConnectSession(
            sessionId, readEventField(event, "userId"), connectEventTimeMs(event));
      }
    } else if (SparkConnectSession.SESSION_CLOSED_EVENT.equals(eventName)) {
      SparkConnectSession session = connectSessions.get(readEventField(event, "sessionId"));
      if (session != null) {
        closeConnectSession(session, connectEventTimeMs(event), "session_closed");
      }
    } else if (SparkConnectSession.OPERATION_FAILED_EVENT.equals(eventName)) {
      // Covers failures with no failed job, such as an analysis error. Like a batch application's
      // SQL failure, a later successful job clears it.
      SparkConnectSession session =
          connectSessions.get(
              SparkConnectSession.sessionIdFromJobTag(readEventField(event, "jobTag")));
      if (session != null) {
        session.touch(connectEventTimeMs(event));
        String error = readEventField(event, "errorMessage");
        session.rollup.sqlExecutionFailed(getErrorMessageWithoutStackTrace(error), error);
      }
    } else {
      // Any other operation event is session activity, including driver-only commands that start
      // no job
      SparkConnectSession session =
          connectSessions.get(
              SparkConnectSession.sessionIdFromJobTag(readEventField(event, "jobTag")));
      if (session != null) {
        session.touch(connectEventTimeMs(event));
      }
    }
  }

  /** Returns the open session, adding it if there is room; null when too many are open. */
  private SparkConnectSession getOrAddConnectSession(
      String sessionId, String userId, long startTimeMs) {
    SparkConnectSession session = connectSessions.get(sessionId);
    if (session != null) {
      return session;
    }
    if (connectSessions.size() >= MAX_COLLECTION_SIZE) {
      if (!connectSessionCapLogged) {
        connectSessionCapLogged = true;
        log.warn(
            "{} Spark Connect sessions are open; jobs of new sessions are reported under the"
                + " server-wide spark.application span",
            MAX_COLLECTION_SIZE);
      }
      return null;
    }
    // Executors added later are observed by onExecutorAdded
    session = new SparkConnectSession(sessionId, userId, startTimeMs, currentExecutorCount);
    connectSessions.put(sessionId, session);
    return session;
  }

  private static long connectEventTimeMs(SparkListenerEvent event) {
    Long eventTime = readEventField(event, "eventTime");
    return eventTime != null ? eventTime : System.currentTimeMillis();
  }

  @SuppressWarnings("unchecked")
  private static <T> T readEventField(SparkListenerEvent event, String accessor) {
    try {
      return (T) event.getClass().getMethod(accessor).invoke(event);
    } catch (ReflectiveOperationException e) {
      log.debug("Unable to read {} from {}", accessor, event.getClass().getName(), e);
      return null;
    }
  }

  /**
   * Returns the Connect session that a job with these properties belongs to, opening its span at
   * the session's first job. Returns null for jobs outside any session, and when too many sessions
   * are open; those jobs keep the server-wide application span.
   */
  private SparkConnectSession getConnectSession(Properties properties, long jobTimeMs) {
    String sessionId = SparkConnectSession.sessionIdFromJobProperties(properties);
    if (sessionId == null) {
      return null;
    }
    // Without a start event (the session started before this listener), it starts at this job
    SparkConnectSession session = getOrAddConnectSession(sessionId, null, jobTimeMs);
    if (session == null) {
      return null;
    }
    if (!session.isOpen()) {
      // Spark copies a session's spark.* settings into its jobs' properties, so a session that
      // sets the OpenLineage parent keys before its first query joins that parent's trace
      OpenlineageParentContext openlineageParent =
          openlineageParent(OpenlineageParentContext.from(properties)).orElse(null);
      DDTraceId traceId =
          openlineageParent != null && !spanLinksEnabled
              ? openlineageParent.getTraceId()
              : idGenerationStrategy.generateTraceId();
      session.open(traceId, idGenerationStrategy.generateSpanId(), openlineageParent);
    }
    session.touch(jobTimeMs);
    session.retainCommonTags(getRuntimeTags(properties));
    return session;
  }

  /** Emits the session's {@code spark.application} span, if it ran a job, and forgets it. */
  private void closeConnectSession(SparkConnectSession session, long timeMs, String reason) {
    closeConnectSession(session, timeMs, reason, null);
  }

  /** Like the above; a failure set by {@code driverFailure} replaces the session's own. */
  private void closeConnectSession(
      SparkConnectSession session, long timeMs, String reason, Predicate<AgentSpan> driverFailure) {
    connectSessions.remove(session.sessionId);
    if (!session.isOpen()) {
      return;
    }
    log.debug("Closing Spark Connect session {} ({})", session.sessionId, reason);
    AgentTracer.SpanBuilder builder =
        buildSparkSpan("spark.application", null)
            .withSpanId(session.spanContext().getSpanId())
            .withStartTimestamp(session.startTimeMs * 1000);
    OpenlineageParentContext openlineageParent = session.openlineageParent();
    if (openlineageParent == null || spanLinksEnabled) {
      // span ID 0: a root with the pre-allocated trace ID, whatever span is active
      builder.asChildOf(new PredeterminedTraceIdContext(session.spanContext().getTraceId()));
    }
    if (openlineageParent != null) {
      // A child of the parent, whose trace ID the session reserved, or a link to it
      captureOpenlineageContextIfPresent(builder, openlineageParent);
    }
    addApplicationTags(builder);
    builder.withTag("spark_connect.session_id", session.sessionId);
    if (session.userId != null) {
      builder.withTag("spark_user", session.userId);
    }
    for (Map.Entry<String, String> tag : session.commonTags().entrySet()) {
      builder.withTag(tag.getKey(), tag.getValue());
    }

    finishScopedApplicationSpan(
        builder, session.rollup, driverFailure, "spark_connect_session", reason, timeMs);
  }

  /**
   * Starts and finishes the {@code spark.application} span of one run within the application. A
   * failure set by {@code driverFailure}, if given, replaces the rollup's.
   */
  private void finishScopedApplicationSpan(
      AgentTracer.SpanBuilder builder,
      SparkApplicationRollup rollup,
      Predicate<AgentSpan> driverFailure,
      String scope,
      String closeReason,
      long endMs) {
    AgentSpan span = builder.start();
    setDataJobsSamplingPriority(span);
    span.setMeasured(true);
    if (driverFailure == null || !driverFailure.test(span)) {
      rollup.applyFailure(span);
    }
    rollup.applyMetrics(span);
    span.setTag("_dd.spark.application_scope", scope);
    span.setTag("_dd.spark.run_close_reason", closeReason);
    span.finish(endMs * 1000);
  }

  @Override
  public void onOtherEvent(SparkListenerEvent event) {
    if (event instanceof StreamingQueryListener.QueryStartedEvent) {
      onStreamingQueryStartedEvent((StreamingQueryListener.QueryStartedEvent) event);
    } else if (event instanceof StreamingQueryListener.QueryProgressEvent) {
      onStreamingQueryProgressEvent((StreamingQueryListener.QueryProgressEvent) event);
    } else if (event instanceof StreamingQueryListener.QueryTerminatedEvent) {
      onStreamingQueryTerminatedEvent((StreamingQueryListener.QueryTerminatedEvent) event);
    } else if (event instanceof SparkListenerSQLExecutionStart) {
      onSQLExecutionStart((SparkListenerSQLExecutionStart) event);
    } else if (event instanceof SparkListenerSQLExecutionEnd) {
      onSQLExecutionEnd((SparkListenerSQLExecutionEnd) event);
    } else if (event.getClass().getName().startsWith(SparkConnectSession.EVENT_PREFIX)) {
      onConnectEvent(event);
    }

    updateAdaptiveSQLPlan(event);
  }

  private <T extends SparkListenerEvent> void notifyOl(Consumer<T> ol, T event) {
    if (!Config.get().isDataJobsOpenLineageEnabled()) {
      log.debug("Ignoring event {} - OpenLineage not enabled", event);
      return;
    }

    if (isStreamingJob) {
      log.debug("Not emitting event when running streaming jobs");
      return;
    }
    if (openLineageSparkListener != null) {
      log.debug(
          "Passing event `{}` to OpenLineageSparkListener", event.getClass().getCanonicalName());
      ol.accept(event);
    } else {
      log.debug("OpenLineageSparkListener is null");
    }
  }

  private static final Class<?> adaptiveExecutionUpdateClass;
  private static final MethodHandle adaptiveExecutionIdMethod;
  private static final MethodHandle adaptiveSparkPlanMethod;

  @SuppressForbidden // Using reflection to avoid splitting the instrumentation once more
  private static Class<?> findAdaptiveExecutionUpdateClass() throws ClassNotFoundException {
    return Class.forName(
        "org.apache.spark.sql.execution.ui.SparkListenerSQLAdaptiveExecutionUpdate");
  }

  static {
    Class<?> executionUpdateClass = null;
    MethodHandle executionIdMethod = null;
    MethodHandle sparkPlanMethod = null;

    try {
      MethodHandles.Lookup lookup = MethodHandles.lookup();

      executionUpdateClass = findAdaptiveExecutionUpdateClass();
      executionIdMethod =
          lookup.findVirtual(
              executionUpdateClass, "executionId", MethodType.methodType(long.class));
      sparkPlanMethod =
          lookup.findVirtual(
              executionUpdateClass, "sparkPlanInfo", MethodType.methodType(SparkPlanInfo.class));
    } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException ignored) {
    }

    adaptiveExecutionUpdateClass = executionUpdateClass;
    adaptiveExecutionIdMethod = executionIdMethod;
    adaptiveSparkPlanMethod = sparkPlanMethod;
  }

  private synchronized void updateAdaptiveSQLPlan(SparkListenerEvent event) {
    try {
      if (adaptiveExecutionUpdateClass != null && adaptiveExecutionUpdateClass.isInstance(event)) {
        long queryId = (long) adaptiveExecutionIdMethod.invoke(event);
        SparkPlanInfo sparkPlanInfo = (SparkPlanInfo) adaptiveSparkPlanMethod.invoke(event);

        sqlPlans.put(queryId, sparkPlanInfo);
      }
    } catch (Throwable ignored) {
    }
  }

  private synchronized void onSQLExecutionStart(SparkListenerSQLExecutionStart sqlStart) {
    sqlPlans.put(sqlStart.executionId(), sqlStart.sparkPlanInfo());
    sqlQueries.put(sqlStart.executionId(), sqlStart);
    notifyOl(x -> openLineageSparkListener.onOtherEvent(x), sqlStart);
  }

  private synchronized void onSQLExecutionEnd(SparkListenerSQLExecutionEnd sqlEnd) {
    DatabricksTaskRun run = sqlToDatabricksTaskRun.remove(sqlEnd.executionId());
    AgentSpan span = sqlSpans.remove(sqlEnd.executionId());
    SparkAggregatedTaskMetrics metrics = sqlMetrics.remove(sqlEnd.executionId());
    sqlQueries.remove(sqlEnd.executionId());
    sqlPlans.remove(sqlEnd.executionId());

    if (span != null) {
      if (metrics != null) {
        metrics.setSpanMetrics(span);
      }
      notifyOl(x -> openLineageSparkListener.onOtherEvent(x), sqlEnd);
      span.finish(sqlEnd.time() * 1000);
    }

    if (databricksTaskRunsEnabled) {
      if (run != null) {
        run.touch(sqlEnd.time());
        // A driver-side failure after the jobs succeeded (e.g. a commit conflict) is only here
        String error = sqlExecutionErrorMessage(sqlEnd);
        if (error != null) {
          run.rollup.sqlExecutionFailed(getErrorMessageWithoutStackTrace(error), error);
        }
      }
      maybeSweep();
    }
  }

  /**
   * Returns the SQL execution's {@code errorMessage}, or null. The field exists from Spark 3.4 as
   * case-class element 2, and spark-common compiles against Spark 2.4, so it is read by position.
   * Spark sets it to {@code Some("")} when the execution succeeds.
   */
  private static String sqlExecutionErrorMessage(SparkListenerSQLExecutionEnd sqlEnd) {
    if (sqlEnd.productArity() < 3) {
      return null;
    }
    Object element = sqlEnd.productElement(2);
    if (element instanceof Option && ((Option<?>) element).isDefined()) {
      Object error = ((Option<?>) element).get();
      if (error instanceof String && !((String) error).isEmpty()) {
        return (String) error;
      }
    }
    return null;
  }

  private synchronized void onStreamingQueryStartedEvent(
      StreamingQueryListener.QueryStartedEvent event) {
    if (streamingQueries.size() > MAX_COLLECTION_SIZE) {
      return;
    }

    streamingQueries.put(event.id(), event);
  }

  private synchronized void onStreamingQueryTerminatedEvent(
      StreamingQueryListener.QueryTerminatedEvent event) {
    StreamingQueryListener.QueryStartedEvent startedEvent = streamingQueries.remove(event.id());

    ArrayList<String> batchesToFinish = new ArrayList<>();

    for (String batchKey : streamingBatchSpans.keySet()) {
      if (batchKey.startsWith(event.id().toString())) {
        batchesToFinish.add(batchKey);
      }
    }

    for (String batchKey : batchesToFinish) {
      AgentSpan batchSpan = streamingBatchSpans.remove(batchKey);
      SparkAggregatedTaskMetrics metrics = streamingBatchMetrics.remove(batchKey);

      if (batchSpan != null) {
        if (metrics != null) {
          metrics.setSpanMetrics(batchSpan);
        }

        batchSpan.setTag("streaming_query.id", event.id());
        batchSpan.setTag("streaming_query.run_id", event.runId());
        batchSpan.setTag("streaming_query.batch_id", getBatchIdFromBatchKey(batchKey));
        if (startedEvent != null) {
          batchSpan.setTag("streaming_query.name", startedEvent.name());
          batchSpan.setTag(DDTags.RESOURCE_NAME, startedEvent.name());
        }

        if (event.exception().isDefined()) {
          String exceptionString = event.exception().get();

          batchSpan.setError(true);
          batchSpan.setErrorMessage(getErrorMessageWithoutStackTrace(exceptionString));
          batchSpan.setTag(DDTags.ERROR_STACK, exceptionString);
        }

        batchSpan.finish();
      }
    }
  }

  private synchronized void onStreamingQueryProgressEvent(
      StreamingQueryListener.QueryProgressEvent event) {
    StreamingQueryProgress progress = event.progress();

    String batchKey =
        getStreamingBatchKey(progress.id().toString(), String.valueOf(progress.batchId()));

    AgentSpan batchSpan = streamingBatchSpans.remove(batchKey);
    SparkAggregatedTaskMetrics metrics = streamingBatchMetrics.remove(batchKey);
    if (batchSpan != null) {
      if (metrics != null) {
        metrics.setSpanMetrics(batchSpan);
      }

      batchSpan.setTag("streaming_query.id", progress.id());
      batchSpan.setTag("streaming_query.run_id", progress.runId());
      batchSpan.setTag("streaming_query.batch_id", progress.batchId());
      batchSpan.setTag("streaming_query.name", progress.name());
      batchSpan.setTag(DDTags.RESOURCE_NAME, progress.name());

      batchSpan.setMetric("spark.num_input_rows", progress.numInputRows());
      batchSpan.setMetric("spark.input_rows_per_second", progress.inputRowsPerSecond());
      batchSpan.setMetric("spark.processed_rows_per_second", progress.processedRowsPerSecond());

      Long watermark = convertStringDateToMillis(progress.eventTime().get("watermark"));
      if (watermark != null) {
        batchSpan.setMetric("spark.event_time.watermark", watermark);

        Long progressTimestamp = convertStringDateToMillis(progress.timestamp());
        if (watermark > 0 && progressTimestamp != null) {
          batchSpan.setMetric("spark.event_time.watermark_gap", progressTimestamp - watermark);
        }
      }
      Long maxEventTime = convertStringDateToMillis(progress.eventTime().get("max"));
      if (maxEventTime != null) {
        batchSpan.setMetric("spark.event_time.max", maxEventTime);
      }
      Long minEventTime = convertStringDateToMillis(progress.eventTime().get("min"));
      if (minEventTime != null) {
        batchSpan.setMetric("spark.event_time.min", minEventTime);
      }

      Long addBatch = progress.durationMs().get("addBatch");
      if (addBatch != null) {
        batchSpan.setMetric("spark.add_batch_duration", addBatch);
      }
      Long getBatch = progress.durationMs().get("getBatch");
      if (getBatch != null) {
        batchSpan.setMetric("spark.get_batch_duration", getBatch);
      }
      Long latestOffset = progress.durationMs().get("latestOffset");
      if (latestOffset != null) {
        batchSpan.setMetric("spark.latest_offset_duration", latestOffset);
      }
      Long queryPlanning = progress.durationMs().get("queryPlanning");
      if (queryPlanning != null) {
        batchSpan.setMetric("spark.query_planing_duration", queryPlanning);
      }
      Long triggerExecution = progress.durationMs().get("triggerExecution");
      if (triggerExecution != null) {
        batchSpan.setMetric("spark.trigger_execution_duration", triggerExecution);
      }
      Long walCommit = progress.durationMs().get("walCommit");
      if (walCommit != null) {
        batchSpan.setMetric("spark.wal_commit_duration", walCommit);
      }

      for (int i = 0; i < progress.sources().length; i++) {
        SourceProgress source = progress.sources()[i];
        String prefix = "spark.source." + i + ".";

        batchSpan.setTag(prefix + "description", source.description());
        batchSpan.setTag(prefix + "start_offset", source.startOffset());
        batchSpan.setTag(prefix + "end_offset", source.endOffset());
        batchSpan.setTag(prefix + "num_input_rows", source.numInputRows());
        batchSpan.setTag(prefix + "input_rows_per_second", source.inputRowsPerSecond());
        batchSpan.setTag(prefix + "processed_rows_per_second", source.processedRowsPerSecond());

        reportKafkaOffsets(batchSpan.getServiceName(), batchSpan, source);
      }

      for (int i = 0; i < progress.stateOperators().length; i++) {
        StateOperatorProgress state = progress.stateOperators()[i];
        String prefix = "spark.state." + i + ".";

        batchSpan.setTag(prefix + "num_rows_total", state.numRowsTotal());
        batchSpan.setTag(prefix + "num_rows_updated", state.numRowsUpdated());
        batchSpan.setTag(prefix + "memory_used_bytes", state.memoryUsedBytes());
      }

      batchSpan.setTag("spark.sink.description", progress.sink().description());

      batchSpan.finish();
    }
  }

  private void setDataJobsSamplingPriority(AgentSpan span) {
    span.setSamplingPriority(PrioritySampling.USER_KEEP, SamplingMechanism.DATA_JOBS);
  }

  private AgentTracer.SpanBuilder buildSparkSpan(String spanName, Properties properties) {
    AgentTracer.SpanBuilder builder =
        tracer.buildSpan("spark", spanName).withSpanType("spark").withTag("app_id", appId);

    if (databricksServiceName != null) {
      builder.withServiceName(databricksServiceName);
    } else if (sparkServiceName != null) {
      builder.withServiceName(sparkServiceName);
      builder.withTag("service_name", sparkServiceName);
    }

    addPropertiesTags(builder, properties);

    return builder;
  }

  private void addPropertiesTags(AgentTracer.SpanBuilder builder, Properties properties) {
    forEachRuntimeTag(properties, builder::withTag);
  }

  /** The {@code spark.datadog.tags.*} properties, without the prefix, as a new mutable map. */
  private Map<String, String> getRuntimeTags(Properties properties) {
    Map<String, String> tags = new HashMap<>();
    forEachRuntimeTag(properties, tags::put);
    return tags;
  }

  /** Passes each {@code spark.datadog.tags.*} property, without the prefix, to {@code action}. */
  private void forEachRuntimeTag(Properties properties, BiConsumer<String, String> action) {
    if (properties == null) {
      return;
    }
    for (String propertyName : properties.stringPropertyNames()) {
      if (propertyName.startsWith(RUNTIME_TAGS_PREFIX)) {
        action.accept(
            propertyName.substring(RUNTIME_TAGS_PREFIX.length()),
            properties.getProperty(propertyName));
      }
    }
  }

  private long stageSpanKey(int stageId, int attemptId) {
    return ((long) stageId << 32) + attemptId;
  }

  /** The stage ID that {@link #stageSpanKey} encoded. */
  private static int stageIdOf(long stageSpanKey) {
    return (int) (stageSpanKey >> 32);
  }

  @SuppressForbidden // split with one-char String use a fast-path without regex usage
  private static String getDatabricksJobId(Properties properties) {
    String jobId = properties.getProperty("spark.databricks.job.id");
    if (jobId != null) {
      return jobId;
    }

    // First fallback, use spark.jobGroup.id with the pattern
    // <scheduler_id>_job-<job_id>-run-<task_run_id>-action-<action_id>
    String jobGroupId = properties.getProperty("spark.jobGroup.id");
    if (jobGroupId != null) {
      int startIndex = jobGroupId.indexOf("job-");
      int endIndex = jobGroupId.indexOf("-run", startIndex);
      if (startIndex != -1 && endIndex != -1) {
        return jobGroupId.substring(startIndex + 4, endIndex);
      }
    }

    // Second fallback, use spark.databricks.workload.id with pattern
    // <org_id>-<job_id>-<task_run_id>
    String workloadId = properties.getProperty("spark.databricks.workload.id");
    if (workloadId != null) {
      String[] parts = workloadId.split("-");
      if (parts.length > 1) {
        return parts[1];
      }
    }

    return null;
  }

  @SuppressForbidden // split with one-char String use a fast-path without regex usage
  private static String getDatabricksJobRunId(
      Properties jobProperties, String databricksClusterName) {
    String jobRunId = jobProperties.getProperty("spark.databricks.job.parentRunId");
    if (jobRunId != null) {
      return jobRunId;
    }

    // Fallback, extract the jobRunId from the cluster name for job clusters having the pattern
    // job-<job_id>-run-<job_run_id>
    String clusterName = jobProperties.getProperty("spark.databricks.clusterUsageTags.clusterName");

    // Using the databricksClusterName as fallback, if not present in jobProperties
    clusterName = (clusterName == null) ? databricksClusterName : clusterName;

    if (clusterName == null) {
      return null;
    }

    // For job cluster, the cluster name has a pattern job-<job_id>-run-<job_run_id>
    String[] parts = clusterName.split("-");
    if (parts.length > 3) {
      return parts[3];
    }

    return null;
  }

  @SuppressForbidden // split with one-char String use a fast-path without regex usage
  private static String getDatabricksTaskRunId(Properties properties, String jobRunId) {
    // spark.databricks.job.runId is the runId of the task, not of the Job, until Databricks 18.2
    String taskRunId = properties.getProperty("spark.databricks.job.runId");
    // On Databricks 18.2+, spark.databricks.job.runId now returns the job run ID
    // There is no easy config key to extract the task run ID, so we use the fallback extraction
    // methods
    // Task run ID is crucial for the spans parent-child relationship inside the trace
    if (taskRunId != null && !taskRunId.equals(jobRunId)) {
      return taskRunId;
    }

    // First fallback, use spark.jobGroup.id with the pattern
    // <scheduler_id>_job-<job_id>-run-<task_run_id>-action-<action_id>
    String jobGroupId = properties.getProperty("spark.jobGroup.id");
    if (jobGroupId != null) {
      int startIndex = jobGroupId.indexOf("run-");
      int endIndex = jobGroupId.indexOf("-action", startIndex);
      if (startIndex != -1 && endIndex != -1) {
        return jobGroupId.substring(startIndex + 4, endIndex);
      }
    }

    // Second fallback, use spark.databricks.workload.id with pattern
    // <org_id>-<job_id>-<task_run_id>
    String workloadId = properties.getProperty("spark.databricks.workload.id");
    if (workloadId != null) {
      String[] parts = workloadId.split("-");
      if (parts.length > 2) {
        return parts[2];
      }
    }

    return null;
  }

  private static final byte[] JOB_RUN_ATTEMPT_NUM_KEY =
      "jobRunAttemptNum".getBytes(StandardCharsets.UTF_8);

  /**
   * Returns the Databricks repair attempt index (0 for the original run, 1+ for each repair). It is
   * not exposed as a first-class Spark property: the only source is the base64 + java-serialized
   * "unity.scope.data" local property, under the key "jobRunAttemptNum". We extract it best-effort
   * by looking at the raw serialized bytes right after that key, without a full deserialization of
   * the stream (e.g. we don't resolve TC_REFERENCE backreferences); on any failure or unexpected
   * shape we return 0, which reproduces the original (non-repair-aware) trace id so correlation is
   * never worse than before.
   */
  // Package-private for testing.
  static int getDatabricksJobRunAttempt(Properties properties) {
    String scopeData = properties.getProperty("unity.scope.data");
    if (scopeData == null) {
      return 0;
    }
    try {
      byte[] decoded = Base64.getDecoder().decode(scopeData);
      int keyIdx = indexOfDatabricksAttemptKey(decoded, JOB_RUN_ATTEMPT_NUM_KEY);
      if (keyIdx < 0) {
        return 0;
      }
      // The (key, value) tuple is serialized back-to-back with no gap, so the value's type tag sits
      // immediately after the key's bytes. It's normally TC_STRING (0x74) with a 2-byte big-endian
      // length prefix, but if this exact attempt string already appeared earlier in the stream
      // (e.g.
      // another Databricks tag also has value "1"), Java's serialization writes a TC_REFERENCE
      // (0x71)
      // back-pointer instead of repeating the string. We don't resolve backreferences -- rather
      // than
      // risk scanning forward and matching an unrelated byte, treat anything other than an
      // immediate
      // TC_STRING as unparseable and fall back to attempt 0.
      int valueStart = keyIdx + JOB_RUN_ATTEMPT_NUM_KEY.length;
      if (valueStart + 3 > decoded.length || decoded[valueStart] != 0x74) {
        return 0;
      }
      int len = ((decoded[valueStart + 1] & 0xff) << 8) | (decoded[valueStart + 2] & 0xff);
      if (len > 0 && len <= 9 && valueStart + 3 + len <= decoded.length) {
        return Integer.parseInt(new String(decoded, valueStart + 3, len, StandardCharsets.UTF_8));
      }
    } catch (Exception e) {
      log.debug("Unable to extract databricks job run attempt from unity.scope.data", e);
    }
    return 0;
  }

  private static int indexOfDatabricksAttemptKey(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private String stackTraceToString(Throwable e) {
    StringWriter stringWriter = new StringWriter();
    e.printStackTrace(new PrintWriter(stringWriter));
    return stringWriter.toString();
  }

  private String getErrorMessageWithoutStackTrace(String errorMessage) {
    if (errorMessage == null) {
      return null;
    }

    int stackTraceIndex = errorMessage.indexOf("\tat ");
    if (stackTraceIndex != -1) {
      return errorMessage.substring(0, stackTraceIndex);
    }

    return errorMessage;
  }

  private long computeCurrentAvailableExecutorTime(long time) {
    long currentAvailableExecutorTime = availableExecutorTime;

    for (SparkListenerExecutorAdded executor : liveExecutors.values()) {
      currentAvailableExecutorTime +=
          (time - executor.time()) * executor.executorInfo().totalCores();
    }

    return currentAvailableExecutorTime;
  }

  private void captureJobParameters(AgentTracer.SpanBuilder builder, Properties properties) {
    for (Tuple2<String, String> conf : sparkConf.getAll()) {
      if (SparkConfAllowList.canCaptureJobParameter(conf._1)) {
        builder.withTag("config." + conf._1.replace(".", "_"), conf._2);
      }
    }

    // Parameters from properties overwrite values from the spark conf
    if (properties != null) {
      for (final Map.Entry<Object, Object> entry : properties.entrySet()) {
        if (SparkConfAllowList.canCaptureJobParameter(entry.getKey().toString())) {
          builder.withTag(
              "config." + entry.getKey().toString().replace('.', '_'), entry.getValue());
        }
      }
    }
    builder.withTag("config.spark_version", sparkVersion);
  }

  private static Long getSqlExecutionId(Properties properties) {
    if (properties == null) {
      return null;
    }

    String sqlExecutionId = properties.getProperty(SQLExecution.EXECUTION_ID_KEY());
    if (sqlExecutionId == null) {
      return null;
    }

    try {
      return Long.parseLong(sqlExecutionId);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Long convertStringDateToMillis(String isoUtcDateStr) {
    if (isoUtcDateStr == null) {
      return null;
    }

    try {
      return OffsetDateTime.parse(isoUtcDateStr).toInstant().toEpochMilli();
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static String getStreamingBatchKey(Properties properties) {
    if (properties == null) {
      return null;
    }

    Object queryId = properties.get("sql.streaming.queryId");
    Object batchId = properties.get("streaming.sql.batchId");

    if (queryId == null || batchId == null) {
      return null;
    }

    return getStreamingBatchKey(queryId.toString(), batchId.toString());
  }

  private static String getStreamingBatchKey(String queryId, String batchId) {
    return queryId + "." + batchId;
  }

  private static String getBatchIdFromBatchKey(String batchKey) {
    return batchKey.substring(batchKey.lastIndexOf(".") + 1);
  }

  private static String getDatabricksServiceName(SparkConf conf, String databricksClusterName) {
    if (Config.get().isServiceNameSetByUser()) {
      return null;
    }

    String serviceName = null;
    String runName = getDatabricksRunName(conf);
    if (runName != null) {
      serviceName = "databricks.job-cluster." + runName;
    } else if (databricksClusterName != null) {
      serviceName = "databricks.all-purpose-cluster." + databricksClusterName;
    }

    return serviceName;
  }

  private static String getSparkServiceName(SparkConf conf, boolean isRunningOnDatabricks) {
    // If config is not set or running on databricks, not changing the service name
    if (!Config.get().useSparkAppNameAsService() || isRunningOnDatabricks) {
      return null;
    }

    // Keep service set by user, except if it is only "spark" or "hadoop" that can be set by USM
    String serviceName = Config.get().getServiceName();
    if (Config.get().isServiceNameSetByUser()
        && !"spark".equals(serviceName)
        && !"hadoop".equals(serviceName)) {
      log.debug("Service '{}' explicitly set by user, not using the application name", serviceName);
      return null;
    }

    String sparkAppName = conf.get("spark.app.name", null);
    if (sparkAppName != null) {
      log.info("Using Spark application name '{}' as the Datadog service name", sparkAppName);
    }

    return sparkAppName;
  }

  private String getServiceForOpenLineage(SparkConf conf, boolean isRunningOnDatabricks) {
    if (isRunningOnDatabricks) {
      return databricksServiceName;
    }
    // Keep service set by user, except if it is only "spark" or "hadoop" that can be set by USM
    String serviceName = Config.get().getServiceName();
    if (Config.get().isServiceNameSetByUser()
        && !"spark".equals(serviceName)
        && !"hadoop".equals(serviceName)) {
      log.debug(
          "Service explicitly set by user, not using the application name. Service name: {}",
          serviceName);
      return serviceName;
    }

    String sparkAppName = conf.get("spark.app.name", null);
    if (sparkAppName != null) {
      log.debug(
          "Using Spark application name as the Datadog service for OpenLineage. Spark application name: {}",
          sparkAppName);
    }

    return sparkAppName;
  }

  private void setupOpenLineageCircuitBreaker() {
    if (!Config.get().isDataJobsOpenLineageTimeoutEnabled()) {
      log.debug("Data Jobs OpenLineage timeout is not enabled");
      return;
    }
    if (!classIsLoadable("io.openlineage.client.circuitBreaker.TimeoutCircuitBreaker")) {
      log.debug(
          "OpenLineage version without timeout circuit breaker. Probably OL version < 1.35.0");
      return;
    }
    if (openLineageSparkConf.contains("spark.openlineage.circuitBreaker.type")) {
      log.debug(
          "Other OpenLineage circuit breaker already configured: {}",
          openLineageSparkConf.get("spark.openlineage.circuitBreaker.type"));
      return;
    }

    openLineageSparkConf.set("spark.openlineage.circuitBreaker.type", "timeout");
    openLineageSparkConf.setIfMissing(
        "spark.openlineage.circuitBreaker.timeoutInSeconds",
        String.valueOf(OL_CIRCUIT_BREAKER_TIMEOUT_IN_SECONDS));
    log.debug(
        "Setting OpenLineage circuit breaker with timeout {} seconds",
        openLineageSparkConf.get("spark.openlineage.circuitBreaker.timeoutInSeconds"));
  }

  private static void reportKafkaOffsets(
      final String appName, final AgentSpan span, final SourceProgress progress) {
    if (!traceConfig().isDataStreamsEnabled()
        || progress == null
        || progress.description() == null) {
      return;
    }

    // check if this is a kafka source
    if (progress.description().toLowerCase(Locale.ROOT).startsWith("kafka")) {
      try {
        // parse offsets from endOffsets json, reported in a format:
        // "topic" -> ["partition":value]
        JsonNode jsonNode = objectMapper.readTree(progress.endOffset());
        Iterator<String> topics = jsonNode.fieldNames();
        // report offsets for all topics / partitions
        while (topics.hasNext()) {
          String topic = topics.next();
          JsonNode topicNode = jsonNode.get(topic);
          // iterate thought reported partitions
          Iterator<String> allPartitions = topicNode.fieldNames();
          while (allPartitions.hasNext()) {
            String partition = allPartitions.next();
            DataStreamsTags tags =
                DataStreamsTags.createWithPartition(
                    "kafka_commit", topic, partition, null, appName);
            AgentTracer.get()
                .getDataStreamsMonitoring()
                .trackBacklog(tags, topicNode.get(partition).asLong());
          }
        }
      } catch (Throwable e) {
        log.debug("Failed to parse kafka offsets", e);
      }
    }
  }

  private static String getDatabricksRunName(SparkConf conf) {
    String allTags = conf.get("spark.databricks.clusterUsageTags.clusterAllTags", null);
    if (allTags == null) {
      return null;
    }

    try {
      // Using the jackson JSON lib used by spark
      // https://mvnrepository.com/artifact/org.apache.spark/spark-core_2.12/3.5.0
      JsonNode jsonNode = objectMapper.readTree(allTags);

      for (JsonNode node : jsonNode) {
        String key = node.get("key").asText();
        if ("RunName".equals(key)) {
          // Databricks jobs launched by Azure Data Factory have an uuid at the end of the name
          return removeUuidFromEndOfString(node.get("value").asText());
        }
      }
    } catch (Exception ignored) {
    }

    return null;
  }

  private static String getAgentHttpUrl() {
    // When the Agent is reachable over a Unix Domain Socket, its URL uses the unix:// scheme.
    // Pass it through so the OpenLineage HTTP transport sends lineage over the socket (requires
    // OpenLineage 1.54+). Any other configuration keeps the original http://host:port behavior,
    // so existing http(s) setups are unaffected.
    String agentUrl = Config.get().getAgentUrl();
    if (agentUrl != null && agentUrl.startsWith("unix:")) {
      return agentUrl;
    }

    StringBuilder sb =
        new StringBuilder("http://")
            .append(Config.get().getAgentHost())
            .append(":")
            .append(Config.get().getAgentPort());
    return sb.toString();
  }

  @SuppressForbidden // called at most once per spark application
  private static String removeUuidFromEndOfString(String input) {
    return input.replaceAll(
        "_[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$", "");
  }
}
