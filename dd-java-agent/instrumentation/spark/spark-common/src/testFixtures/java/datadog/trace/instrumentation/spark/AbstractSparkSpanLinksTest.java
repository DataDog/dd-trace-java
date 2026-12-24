package datadog.trace.instrumentation.spark;

import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_DATABRICKS_INJECTED_PARENT_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_OPENLINEAGE_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTags;
import datadog.trace.api.DDTraceId;
import datadog.trace.bootstrap.InstanceStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanLink;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.spark.SparkConf;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.JobSucceeded$;
import org.apache.spark.scheduler.SparkListener;
import org.apache.spark.scheduler.SparkListenerApplicationEnd;
import org.apache.spark.scheduler.SparkListenerApplicationStart;
import org.apache.spark.scheduler.SparkListenerInterface;
import org.apache.spark.scheduler.SparkListenerJobEnd;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.execution.QueryExecution;
import org.apache.spark.sql.execution.SQLExecution$;
import org.apache.spark.sql.execution.SparkPlanInfo;
import org.apache.spark.sql.execution.metric.SQLMetricInfo;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionEnd;
import org.apache.spark.util.AccumulatorV2;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import scala.Function0;
import scala.Option;

/** Versioned behavior coverage for independent Spark application traces. */
@WithConfig(key = DATA_JOBS_ENABLED, value = "true")
@WithConfig(key = DATA_JOBS_OPENLINEAGE_ENABLED, value = "true")
@WithConfig(key = "integration.spark.enabled", value = "true")
@WithConfig(key = "integration.spark-openlineage.enabled", value = "true")
public abstract class AbstractSparkSpanLinksTest extends AbstractInstrumentationTest {
  private static final String PARENT_RUN_ID = "ad3b6baa-8d88-3b38-8dbe-f06232249a84";
  private static final String ROOT_PARENT_RUN_ID = "01964820-5280-7674-b04e-82fbed085f39";
  private SparkSession currentSession;

  @BeforeEach
  void resetSparkState() {
    AbstractDatadogSparkListener.listener = null;
  }

  @AfterEach
  void stopSparkAndClearOpenLineageStore() {
    if (currentSession != null) {
      currentSession.stop();
      currentSession = null;
    }
    InstanceStore.of(SparkListenerInterface.class).remove("openLineageListener");
    InstanceStore.of(SparkConf.class).remove("openLineageSparkConf");
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
  }

  @Test
  void flagsUnsetKeepLegacyOpenLineageTopology() throws Exception {
    assertOpenLineageMode(false);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "false")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "false")
  void bothFlagsDisabledKeepLegacyOpenLineageTopology() throws Exception {
    assertOpenLineageMode(false);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "false")
  void dedicatedFlagCreatesIndependentApplicationTrace() throws Exception {
    assertOpenLineageMode(true);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "false")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "true")
  void experimentalFlagCreatesIndependentApplicationTrace() throws Exception {
    assertOpenLineageMode(true);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "true")
  void bothFlagsCreateOneIndependentApplicationTraceAndLink() throws Exception {
    assertOpenLineageMode(true);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "false")
  void listenerKeepsItsConstructionTimeMode() throws Exception {
    SparkSession spark = newSession("fixed-listener-mode", false, true);
    OpenlineageParentContext external =
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new);
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "false");
    injectSysConfig(DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, "false");

    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");

    assertEquals(0, application.getParentId());
    assertNotEquals(external.getTraceId(), application.getTraceId());
    assertLink(application, external.getTraceId(), external.getSpanId());
    assertEquals(application.getSpanId(), job.getParentId());
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  void keepsSqlJobsInsideTheApplicationTrace() throws Exception {
    SparkSession spark = newSession("sql-topology", false, false);
    spark.range(0, 10).coalesce(1).count();
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan sql = onlySpan(trace, "spark.sql");
    DDSpan job = onlySpan(trace, "spark.job");
    List<DDSpan> stages = spans(trace, "spark.stage");

    assertEquals(0, application.getParentId());
    assertEquals(application.getSpanId(), sql.getParentId());
    assertEquals(sql.getSpanId(), job.getParentId());
    assertFalse(stages.isEmpty());
    assertTrue(stages.stream().allMatch(s -> s.getParentId() == job.getSpanId()));
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  void ignoresAmbientActiveSpan() throws Exception {
    AgentSpan ambient = startSpan("test", "ambient");
    DDTraceId reservedTraceId;
    try (ContextScope ignored = activateSpan(ambient)) {
      MinimalSparkListener listener =
          new MinimalSparkListener(new SparkConf(false), "ambient-context", "test");
      reservedTraceId = listener.getTraceIdForOpenLineage();
      listener.finishApplication(System.currentTimeMillis(), null, 0, null);
    } finally {
      ambient.finish();
    }

    writer.waitForTraces(2);
    List<DDSpan> allSpans = allReportedSpans();
    DDSpan application = onlySpan(allSpans, "spark.application");
    DDSpan ambientSpan = onlySpan(allSpans, "ambient");

    assertEquals(0, application.getParentId());
    assertNotEquals(ambientSpan.getTraceId(), application.getTraceId());
    assertEquals(reservedTraceId, application.getTraceId());
  }

  @ParameterizedTest(name = "forwarding: dedicated={0}, experimental={1}, parent={2}")
  @CsvSource({"true, false, true", "true, false, false", "false, true, true", "false, true, false"})
  void forwardsReservedTraceIdBeforeBatchWork(
      boolean dedicated, boolean experimental, boolean openLineage) throws Exception {
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, Boolean.toString(dedicated));
    injectSysConfig(DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, Boolean.toString(experimental));
    RecordingSparkListener openLineageListener = new RecordingSparkListener();
    SparkConf forwardedConf = new SparkConf(false);
    InstanceStore.of(SparkListenerInterface.class).put("openLineageListener", openLineageListener);
    InstanceStore.of(SparkConf.class).put("openLineageSparkConf", forwardedConf);

    SparkSession spark = newSession("openlineage-forwarding", false, openLineage);
    spark.sparkContext().listenerBus().waitUntilEmpty(10000);
    AbstractDatadogSparkListener listener = AbstractDatadogSparkListener.listener;
    assertNotNull(listener);
    Field applicationSpan = AbstractDatadogSparkListener.class.getDeclaredField("applicationSpan");
    applicationSpan.setAccessible(true);
    assertNull(applicationSpan.get(listener), "application startup must keep the span lazy");

    DDTraceId forwardedTraceId = listener.getTraceIdForOpenLineage();
    assertNotEquals(DDTraceId.ZERO, forwardedTraceId);
    assertNull(applicationSpan.get(listener), "trace-ID forwarding must keep the span lazy");
    List<String> runTags =
        Arrays.asList(Pattern.compile(";").split(forwardedConf.get("spark.openlineage.run.tags")));
    assertTrue(runTags.contains("_dd.trace_id:" + forwardedTraceId));

    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");
    List<DDSpan> stages = spans(trace, "spark.stage");
    assertEquals(1, openLineageListener.applicationStarts.get());
    assertEquals(1, openLineageListener.applicationEnds.get());
    assertEquals(forwardedTraceId, application.getTraceId());
    assertEquals(0, application.getParentId());
    assertEquals(application.getSpanId(), job.getParentId());
    assertEquals(2, stages.size());
    assertTrue(stages.stream().allMatch(stage -> stage.getParentId() == job.getSpanId()));
    assertTrue(trace.stream().allMatch(span -> span.getTraceId().equals(forwardedTraceId)));
    assertTrue(runTags.contains("_dd.ol_intake.emit_spans:false"));
    if (openLineage) {
      OpenlineageParentContext external =
          OpenlineageParentContext.from(spark.sparkContext().getConf())
              .orElseThrow(AssertionError::new);
      assertNotEquals(external.getTraceId(), application.getTraceId());
      assertLink(application, external.getTraceId(), external.getSpanId());
    } else {
      assertTrue(application.getLinks().isEmpty());
    }
    assertEquals(4, trace.size(), "the forwarded listener must not duplicate tracer spans");
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void dedicatedFlagTurnsDatabricksTaskRunsIntoLinkedApplicationTraces() throws Exception {
    assertSequentialDatabricksTaskRuns();
  }

  @Test
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void experimentalFlagTurnsDatabricksTaskRunsIntoLinkedApplicationTraces() throws Exception {
    assertSequentialDatabricksTaskRuns();
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "true")
  void databricksForwardsTheOpenLineageParentTraceId() throws Exception {
    SparkSession spark = newSession("databricks-openlineage-identity", true, true);
    assertEquals(
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new)
            .getTraceId(),
        AbstractDatadogSparkListener.listener.getTraceIdForOpenLineage());
    stopCurrentSession();
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void keepsDatabricksSqlJobsInsideTheTaskRunTrace() throws Exception {
    SparkSession spark = newSession("databricks-sql-topology", true, false);
    setDatabricksTask(spark, "1234", "5678", "9012");
    spark.range(0, 10).coalesce(1).count();
    stopCurrentSession();

    // [spark.sql, spark.job, spark.stage...], then [spark.application]
    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    List<DDSpan> allSpans = allReportedSpans();
    DDSpan application = assertTaskRunApplication(allSpans, "9012");
    DDSpan sql = onlySpan(allSpans, "spark.sql");
    DDSpan job = onlySpan(allSpans, "spark.job");

    // A successful SQL execution ends with an empty error message from Spark 3.4
    assertFalse(application.isError());

    assertEquals(application.getTraceId(), sql.getTraceId());
    assertEquals(application.getSpanId(), sql.getParentId());
    assertEquals(application.getTraceId(), job.getTraceId());
    assertEquals(sql.getSpanId(), job.getParentId());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @WithConfig(key = DATA_JOBS_DATABRICKS_INJECTED_PARENT_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void injectedNotebookContextPropagatesThroughRealSparkLocalProperties(boolean links)
      throws Exception {
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, Boolean.toString(links));
    injectSysConfig(DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, "false");
    SparkSession spark = newSession("databricks-injected-notebook", true, false);
    setDatabricksTask(spark, "42", "5678", "777");
    spark.sparkContext().setLocalProperty("spark.datadog.databricks.root_job_id", "1234");
    spark.sparkContext().setLocalProperty("spark.datadog.databricks.root_job_run_id", "5678");
    spark.sparkContext().setLocalProperty("spark.datadog.databricks.root_task_run_id", "9012");
    spark.sparkContext().setLocalProperty("spark.datadog.databricks.run_id", "777");
    spark.sparkContext().setLocalProperty("spark.databricks.notebook.path", "/Shared/child");
    String runUrl = "https://workspace.example.com/jobs/42/runs/1?o=99";
    spark.sparkContext().setLocalProperty("spark.datadog.tags.databricks_run_url", runUrl);
    spark.range(0, 10).coalesce(1).count();
    stopCurrentSession();

    writer.waitForTraces(links ? 2 : 1);
    List<DDSpan> all = allReportedSpans();
    DatabricksParentContext root = new DatabricksParentContext("1234", "5678", "9012", 0);
    DDSpan sql = onlySpan(all, "spark.sql");
    DDSpan job = onlySpan(all, "spark.job");
    DDSpan top = links ? onlySpan(all, "spark.application") : sql;
    if (links) {
      assertNotEquals(root.getTraceId(), top.getTraceId());
      assertEquals(0L, top.getParentId());
      assertLink(top, root.getTraceId(), root.getSpanId());
      assertEquals(top.getSpanId(), sql.getParentId());
      assertEquals("databricks_notebook_run", top.getTag("_dd.spark.application_scope"));
    } else {
      assertEquals(root.getTraceId(), top.getTraceId());
      assertEquals(root.getSpanId(), top.getParentId());
      assertTrue(top.getLinks().isEmpty());
      assertTrue(spans(all, "spark.application").isEmpty());
    }
    assertEquals(sql.getSpanId(), job.getParentId());
    for (DDSpan span : Arrays.asList(top, sql, job)) {
      assertEquals(top.getTraceId(), span.getTraceId());
      assertEquals("1234", span.getTag("databricks_job_id"));
      assertEquals("9012", span.getTag("databricks_task_run_id"));
      assertEquals("42", span.getTag("databricks_notebook_workflow_job_id"));
      assertEquals("777", span.getTag("databricks_notebook_run_id"));
      assertEquals("/Shared/child", span.getTag("notebook_path"));
      assertEquals(runUrl, span.getTag("databricks_run_url"));
      assertNull(span.getTag("databricks_root_run_url"));
    }
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void analysisFailureAloneEmitsNoTaskRunApplication() throws Exception {
    SparkSession spark = newSession("databricks-analysis-failure", true, false);
    setDatabricksTask(spark, "1234", "5678", "9012");
    try {
      spark.sql("select * from missing_table");
      fail("expected an analysis failure");
    } catch (Exception expected) {
      // No job runs, so no task run opens
    }
    stopCurrentSession();

    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void sqlExecutionFailingAfterItsJobErrorsTheTaskRunApplication() throws Exception {
    assumeSqlExecutionEndHasErrorMessage();
    SparkSession spark = newSession("databricks-sql-end-failure", true, false);
    setDatabricksTask(spark, "1234", "5678", "9012");
    runSqlExecutionFailingAfterItsJob(spark, "Delta commit conflict");
    stopCurrentSession();

    writer.waitForTraces(2);
    DDSpan application = assertTaskRunApplication(allReportedSpans(), "9012");
    assertTrue(application.isError());
    assertEquals("Spark SQL Failed", application.getTag(DDTags.ERROR_TYPE));
    String message = String.valueOf(application.getTag(DDTags.ERROR_MSG));
    assertTrue(message.contains("Delta commit conflict"), message);
    assertFalse(message.contains("\tat "), message);
    assertTrue(String.valueOf(application.getTag(DDTags.ERROR_STACK)).contains("\tat "));
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void cancelledSqlExecutionDoesNotErrorTheTaskRunApplication() throws Exception {
    assumeSqlExecutionEndHasErrorMessage();
    SparkSession spark = newSession("databricks-sql-end-cancelled", true, false);
    setDatabricksTask(spark, "1234", "5678", "9012");
    runSqlExecutionFailingAfterItsJob(spark, "Query cancelled by the user");
    stopCurrentSession();

    writer.waitForTraces(2);
    DDSpan application = assertTaskRunApplication(allReportedSpans(), "9012");
    assertFalse(application.isError());
    assertNull(application.getTag(DDTags.ERROR_TYPE));
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "3600")
  void laterSuccessfulJobClearsTheSqlExecutionFailure() throws Exception {
    assumeSqlExecutionEndHasErrorMessage();
    SparkSession spark = newSession("databricks-sql-end-recovered", true, false);
    setDatabricksTask(spark, "1234", "5678", "9012");
    runSqlExecutionFailingAfterItsJob(spark, "Delta commit conflict");
    spark.range(0, 10).coalesce(1).count();
    stopCurrentSession();

    writer.waitForTraces(3);
    DDSpan application = assertTaskRunApplication(allReportedSpans(), "9012");
    assertFalse(application.isError());
    assertNull(application.getTag(DDTags.ERROR_TYPE));
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
  void applicationEndPreservesCallbackDrivenJobFinalization() throws Exception {
    SparkSession spark = newSession("callback-driven-finalization", false, false);
    AbstractDatadogSparkListener listener = AbstractDatadogSparkListener.listener;
    assertNotNull(listener);

    listener.onJobStart(jobStart(9001));
    stopCurrentSession();
    assertEquals(0, writer.size());
    listener.onJobEnd(
        new SparkListenerJobEnd(9001, System.currentTimeMillis(), JobSucceeded$.MODULE$));

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");
    assertEquals(application.getSpanId(), job.getParentId());
    assertEquals(2, trace.size());
  }

  private void assertSequentialDatabricksTaskRuns() throws Exception {
    SparkSession spark = newSession("databricks-task-runs", true, false);
    setDatabricksTask(spark, "1234", "5678", "9012");
    TestSparkComputation.generateTestSparkComputation(spark);
    setDatabricksTask(spark, "1234", "5678", "9013");
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    // Each run reports [spark.job, spark.stage...], then [spark.application]
    writer.waitForTraces(4);
    assertEquals(4, writer.size());
    List<DDSpan> allSpans = allReportedSpans();
    assertEquals(2, spans(allSpans, "spark.application").size());
    assertEquals(2, spans(allSpans, "spark.job").size());
    for (String taskRunId : Arrays.asList("9012", "9013")) {
      DDSpan application = assertTaskRunApplication(allSpans, taskRunId);
      List<DDSpan> trace =
          allSpans.stream()
              .filter(span -> span.getTraceId().equals(application.getTraceId()))
              .collect(Collectors.toList());
      DDSpan job = onlySpan(trace, "spark.job");
      List<DDSpan> stages = spans(trace, "spark.stage");

      assertEquals(application.getSpanId(), job.getParentId());
      assertFalse(stages.isEmpty());
      assertTrue(stages.stream().allMatch(s -> s.getParentId() == job.getSpanId()));
    }
  }

  /** Asserts the shape of the one task-run application span reported for {@code taskRunId}. */
  private static DDSpan assertTaskRunApplication(List<DDSpan> spans, String taskRunId) {
    List<DDSpan> matches =
        spans(spans, "spark.application").stream()
            .filter(span -> taskRunId.equals(String.valueOf(span.getTag("databricks_task_run_id"))))
            .collect(Collectors.toList());
    assertEquals(1, matches.size(), "expected exactly one spark.application span for " + taskRunId);
    DDSpan application = matches.get(0);
    DatabricksParentContext task = new DatabricksParentContext("1234", "5678", taskRunId, 0);

    assertEquals(0, application.getParentId());
    assertNotEquals(task.getTraceId(), application.getTraceId());
    assertLink(application, task.getTraceId(), task.getSpanId());
    assertEquals(
        "databricks_task_run", String.valueOf(application.getTag("_dd.spark.application_scope")));
    assertEquals("shutdown", String.valueOf(application.getTag("_dd.spark.run_close_reason")));
    return application;
  }

  private void assertOpenLineageMode(boolean enabled) throws Exception {
    SparkSession spark = newSession("flag-mode-" + enabled, false, true);
    OpenlineageParentContext external =
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new);
    DDTraceId forwardedTraceId = AbstractDatadogSparkListener.listener.getTraceIdForOpenLineage();
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");
    List<DDSpan> stages = spans(trace, "spark.stage");

    assertEquals(forwardedTraceId, application.getTraceId());
    assertEquals(application.getSpanId(), job.getParentId());
    assertFalse(stages.isEmpty());
    assertTrue(stages.stream().allMatch(s -> s.getParentId() == job.getSpanId()));
    assertTrue(trace.stream().allMatch(s -> s.getTraceId().equals(application.getTraceId())));
    if (enabled) {
      assertEquals(0, application.getParentId());
      assertNotEquals(external.getTraceId(), application.getTraceId());
      assertLink(application, external.getTraceId(), external.getSpanId());
    } else {
      assertEquals(external.getSpanId(), application.getParentId());
      assertEquals(external.getTraceId(), application.getTraceId());
      assertTrue(application.getLinks().isEmpty());
    }
  }

  private SparkSession newSession(String appName, boolean databricks, boolean openLineage) {
    SparkSession.Builder builder =
        SparkSession.builder()
            .master("local[2]")
            .appName(appName)
            .config("spark.default.parallelism", "2")
            .config("spark.sql.shuffle.partitions", "2")
            .config("spark.ui.enabled", "false");
    if (databricks) {
      builder
          .config("spark.databricks.sparkContextId", "test-context")
          .config("spark.databricks.clusterUsageTags.clusterName", "job-1234-run-5678-Job_cluster");
    }
    if (openLineage) {
      builder
          .config("spark.openlineage.parentRunId", PARENT_RUN_ID)
          .config("spark.openlineage.parentJobNamespace", "default")
          .config("spark.openlineage.parentJobName", "parent-job")
          .config("spark.openlineage.rootParentRunId", ROOT_PARENT_RUN_ID)
          .config("spark.openlineage.rootParentJobNamespace", "default")
          .config("spark.openlineage.rootParentJobName", "root-job");
    }
    currentSession = builder.getOrCreate();
    return currentSession;
  }

  private void stopCurrentSession() {
    SparkSession spark = currentSession;
    currentSession = null;
    spark.stop();
  }

  private List<DDSpan> waitForSingleTrace() throws Exception {
    writer.waitForTraces(1);
    assertEquals(1, writer.size());
    return writer.get(0);
  }

  private List<DDSpan> allReportedSpans() {
    return writer.stream().flatMap(List::stream).collect(Collectors.toList());
  }

  private static List<DDSpan> spans(List<DDSpan> spans, String operationName) {
    return spans.stream()
        .filter(span -> operationName.contentEquals(span.getOperationName()))
        .collect(Collectors.toList());
  }

  private static DDSpan onlySpan(List<DDSpan> spans, String operationName) {
    List<DDSpan> matches = spans(spans, operationName);
    assertEquals(1, matches.size(), "expected exactly one " + operationName + " span");
    return matches.get(0);
  }

  private static void assertLink(DDSpan span, DDTraceId traceId, long spanId) {
    assertEquals(1, span.getLinks().size());
    AgentSpanLink link = span.getLinks().get(0);
    assertEquals(traceId, link.traceId());
    assertEquals(spanId, link.spanId());
  }

  private static void setDatabricksTask(
      SparkSession spark, String jobId, String jobRunId, String taskRunId) {
    spark.sparkContext().setLocalProperty("spark.databricks.job.id", jobId);
    spark.sparkContext().setLocalProperty("spark.databricks.job.parentRunId", jobRunId);
    spark.sparkContext().setLocalProperty("spark.databricks.job.runId", taskRunId);
  }

  /** {@code SparkListenerSQLExecutionEnd.errorMessage} exists from Spark 3.4. */
  private static void assumeSqlExecutionEndHasErrorMessage() {
    assumeTrue(
        Arrays.stream(SparkListenerSQLExecutionEnd.class.getConstructors())
            .anyMatch(constructor -> constructor.getParameterCount() >= 3),
        "SparkListenerSQLExecutionEnd has no errorMessage before Spark 3.4");
  }

  /**
   * Runs a job inside an SQL execution, then fails on the driver as a commit would, so the
   * execution ends with an error after its job succeeded.
   */
  private static void runSqlExecutionFailingAfterItsJob(SparkSession spark, String failure)
      throws Exception {
    QueryExecution queryExecution = spark.range(0, 10).coalesce(1).queryExecution();
    Function0<Object> body =
        () -> {
          queryExecution.toRdd().count();
          throw new IllegalStateException(failure);
        };
    // The signature differs on the Spark 2.4 compile classpath
    Method withNewExecutionId =
        SQLExecution$.MODULE$
            .getClass()
            .getMethod("withNewExecutionId", QueryExecution.class, Option.class, Function0.class);
    try {
      withNewExecutionId.invoke(
          SQLExecution$.MODULE$, queryExecution, Option.apply("driver-failure"), body);
      fail("expected the SQL execution to fail");
    } catch (InvocationTargetException e) {
      assertEquals(failure, e.getCause().getMessage());
    }
  }

  private static SparkListenerJobStart jobStart(int jobId) {
    // Spark changed this constructor from scala.collection.Seq to immutable.Seq in Scala 2.13.
    // Reflection keeps this shared fixture binary-compatible with both Scala versions.
    try {
      for (Constructor<?> constructor : SparkListenerJobStart.class.getConstructors()) {
        if (constructor.getParameterCount() == 4) {
          return (SparkListenerJobStart)
              constructor.newInstance(
                  jobId,
                  System.currentTimeMillis(),
                  scala.collection.immutable.Nil$.MODULE$,
                  new Properties());
        }
      }
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("could not construct SparkListenerJobStart", e);
    }
    throw new AssertionError("missing SparkListenerJobStart constructor");
  }

  private static final class MinimalSparkListener extends AbstractDatadogSparkListener {
    private MinimalSparkListener(SparkConf conf, String appId, String sparkVersion) {
      super(conf, appId, sparkVersion);
    }

    @Override
    protected String getSparkJobName(SparkListenerJobStart jobStart) {
      return null;
    }

    @Override
    protected ArrayList<Integer> getSparkJobStageIds(SparkListenerJobStart jobStart) {
      return new ArrayList<>();
    }

    @Override
    protected int getStageCount(SparkListenerJobStart jobStart) {
      return 0;
    }

    @Override
    protected java.util.Collection<SparkPlanInfo> getPlanInfoChildren(SparkPlanInfo info) {
      return Collections.emptyList();
    }

    @Override
    protected List<SQLMetricInfo> getPlanInfoMetrics(SparkPlanInfo info) {
      return Collections.emptyList();
    }

    @Override
    protected int[] getStageParentIds(StageInfo info) {
      return new int[0];
    }

    @Override
    protected List<AccumulatorV2> getExternalAccumulators(TaskMetrics metrics) {
      return Collections.emptyList();
    }
  }

  private static final class RecordingSparkListener extends SparkListener {
    private final AtomicInteger applicationStarts = new AtomicInteger();
    private final AtomicInteger applicationEnds = new AtomicInteger();

    @Override
    public void onApplicationStart(SparkListenerApplicationStart event) {
      applicationStarts.incrementAndGet();
    }

    @Override
    public void onApplicationEnd(SparkListenerApplicationEnd event) {
      applicationEnds.incrementAndGet();
    }
  }
}
