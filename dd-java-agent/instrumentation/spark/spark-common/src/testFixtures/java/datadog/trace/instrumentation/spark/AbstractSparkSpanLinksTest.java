package datadog.trace.instrumentation.spark;

import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_OPENLINEAGE_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTags;
import datadog.trace.api.DDTraceId;
import datadog.trace.bootstrap.InstanceStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanLink;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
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
import org.apache.spark.sql.execution.SparkPlanInfo;
import org.apache.spark.sql.execution.metric.SQLMetricInfo;
import org.apache.spark.util.AccumulatorV2;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "false")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "false")
  void bothFlagsDisabledKeepLegacyOpenLineageTopology() throws Exception {
    assertOpenLineageMode(false);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "false")
  void dedicatedFlagCreatesIndependentApplicationTrace() throws Exception {
    assertOpenLineageMode(true);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "false")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "true")
  void experimentalFlagCreatesIndependentApplicationTrace() throws Exception {
    assertOpenLineageMode(true);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "true")
  void bothFlagsCreateOneIndependentApplicationTraceAndLink() throws Exception {
    assertOpenLineageMode(true);
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  @WithConfig(key = DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, value = "false")
  void listenerKeepsItsConstructionTimeMode() throws Exception {
    SparkSession spark = newDatabricksSession("fixed-listener-mode");
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS, "false");
    injectSysConfig(DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, "false");

    setDatabricksTask(spark, "1234", "5678", "9012", null);
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");
    DatabricksParentContext external = new DatabricksParentContext("1234", "5678", "9012", 0);

    assertEquals(0, application.getParentId());
    assertEquals(application.getSpanId(), job.getParentId());
    assertLink(application, external.getTraceId(), external.getSpanId());
    assertTrue(job.getLinks().isEmpty());
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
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
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void ignoresAmbientActiveSpan() throws Exception {
    AgentSpan ambient = startSpan("test", "ambient");
    try (ContextScope ignored = activateSpan(ambient)) {
      MinimalSparkListener listener =
          new MinimalSparkListener(new SparkConf(false), "ambient-context", "test");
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
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void forwardsOpenLineageWithoutTraceIdRunTag() throws Exception {
    RecordingSparkListener openLineageListener = new RecordingSparkListener();
    SparkConf forwardedConf = new SparkConf(false);
    InstanceStore.of(SparkListenerInterface.class).put("openLineageListener", openLineageListener);
    InstanceStore.of(SparkConf.class).put("openLineageSparkConf", forwardedConf);

    SparkSession spark = newSession("openlineage-forwarding", false, true);
    OpenlineageParentContext external =
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    List<String> runTags =
        Arrays.asList(Pattern.compile(";").split(forwardedConf.get("spark.openlineage.run.tags")));

    assertEquals(1, openLineageListener.applicationStarts.get());
    assertEquals(1, openLineageListener.applicationEnds.get());
    assertFalse(runTags.stream().anyMatch(tag -> tag.startsWith("_dd.trace_id:")));
    assertTrue(runTags.contains("_dd.ol_intake.emit_spans:false"));
    assertLink(application, external.getTraceId(), external.getSpanId());
    assertEquals(1, trace.size(), "the forwarded listener must not duplicate tracer spans");
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void tracesEachDatabricksTaskRunSeparately() throws Exception {
    SparkSession spark = newSession("shared-databricks-driver", true, true);
    OpenlineageParentContext openlineageContext =
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new);

    setDatabricksTask(spark, "1234", "5678", "9012", null);
    TestSparkComputation.generateTestSparkComputation(spark);
    spark.range(4).collectAsList();
    setDatabricksTask(spark, "1234", "5678", "3456", null);
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    List<DDSpan> roots = spans(allReportedSpans(), "spark.application");
    assertEquals(2, roots.size());
    assertNotEquals(roots.get(0).getTraceId(), roots.get(1).getTraceId());
    assertEquals(
        Arrays.asList("3456", "9012"),
        roots.stream()
            .map(root -> (String) root.getTag("databricks_task_run_id"))
            .sorted()
            .collect(Collectors.toList()));
    for (List<DDSpan> trace : writer) {
      DDSpan root = onlySpan(trace, "spark.application");
      String taskRunId = (String) root.getTag("databricks_task_run_id");
      assertEquals(openlineageContext.getParentRunId(), root.getTag("openlineage_parent_run_id"));
      assertEquals(
          openlineageContext.getRootParentRunId(), root.getTag("openlineage_root_parent_run_id"));
      assertTaskTrace(trace, new DatabricksParentContext("1234", "5678", taskRunId, 0));
      if ("9012".equals(taskRunId)) {
        DDSpan sql = onlySpan(trace, "spark.sql");
        assertEquals(root.getSpanId(), sql.getParentId());
        List<DDSpan> jobs = spans(trace, "spark.job");
        assertEquals(2, jobs.size());
        assertTrue(jobs.stream().anyMatch(job -> job.getParentId() == sql.getSpanId()));
        assertTrue(jobs.stream().anyMatch(job -> job.getParentId() == root.getSpanId()));
      } else {
        assertEquals(root.getSpanId(), onlySpan(trace, "spark.job").getParentId());
      }
    }
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void linksRepairedDatabricksAttemptWithoutReusingItsTraceId() throws Exception {
    SparkSession spark = newDatabricksSession("repaired-databricks-run");
    setDatabricksTask(spark, "1234", "5678", "3456", null);
    TestSparkComputation.generateTestSparkComputation(spark);
    setDatabricksTask(spark, "1234", "5678", "3456", encodedRepairAttempt(1));
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    DatabricksParentContext original = new DatabricksParentContext("1234", "5678", "3456", 0);
    DatabricksParentContext repaired = new DatabricksParentContext("1234", "5678", "3456", 1);
    List<DDSpan> first = writer.get(0);
    List<DDSpan> second = writer.get(1);
    if (onlySpan(first, "spark.application")
        .getLinks()
        .get(0)
        .traceId()
        .equals(repaired.getTraceId())) {
      first = writer.get(1);
      second = writer.get(0);
    }
    assertTaskTrace(first, original);
    assertTaskTrace(second, repaired);
    assertNotEquals(
        onlySpan(first, "spark.application").getTraceId(),
        onlySpan(second, "spark.application").getTraceId());
  }

  @ParameterizedTest
  @CsvSource({
    "job-1234-run-5678-Job_cluster, , 5678",
    "analytics-shared-spark-prod, ,",
    "job-2468-run-5678, ,",
    "analytics-shared-spark-prod, 5678, 5678"
  })
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void taskScopedJobGroupsSeparateSiblings(
      String clusterName, String parentRunId, String expectedJobRunId) throws Exception {
    SparkSession spark = newDatabricksSession("sibling-tasks-with-ambiguous-run-id");
    setDatabricksTask(spark, "1234", parentRunId, "5678", null);
    spark
        .sparkContext()
        .setLocalProperty("spark.databricks.clusterUsageTags.clusterName", clusterName);
    for (String taskRunId : Arrays.asList("9012", "3456")) {
      spark
          .sparkContext()
          .setLocalProperty(
              "spark.jobGroup.id", "scheduler_job-1234-run-" + taskRunId + "-action-1");
      TestSparkComputation.generateTestSparkComputation(spark);
    }
    stopCurrentSession();

    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    DDSpan firstRoot = onlySpan(writer.get(0), "spark.application");
    DDSpan secondRoot = onlySpan(writer.get(1), "spark.application");
    assertNotEquals(firstRoot.getTraceId(), secondRoot.getTraceId());
    List<String> taskRuns = new ArrayList<>();
    for (List<DDSpan> trace : writer) {
      DDSpan root = onlySpan(trace, "spark.application");
      String taskRunId = (String) root.getTag("databricks_task_run_id");
      assertNotNull(taskRunId);
      taskRuns.add(taskRunId);
      assertEquals(expectedJobRunId, root.getTag("databricks_job_run_id"));
      DatabricksParentContext external =
          new DatabricksParentContext("1234", expectedJobRunId, taskRunId, 0);
      assertLink(root, external.getTraceId(), external.getSpanId());
      DDSpan job = onlySpan(trace, "spark.job");
      assertEquals(root.getSpanId(), job.getParentId());
      assertTrue(job.getLinks().isEmpty());
    }
    Collections.sort(taskRuns);
    assertEquals(Arrays.asList("3456", "9012"), taskRuns);
  }

  @ParameterizedTest
  @CsvSource({
    "1234, , 9012, ,", // No task-scoped data on a job cluster
    "1234, , 5678, scheduler_job-2468-run-9012-action-1,",
    "1234, , 5678, scheduler_job-1234-run-prod-action-1, 01-1234-9012-extra",
    "1234, , 5678, scheduler_job-1234-run-9012-action-1, 01-1234-3456",
    "1234, 5678, 9012, scheduler_job-1234-run-3456-action-1,",
    "1234, , 5678, , 01-1234-9223372036854775808",
    "1234, prod, 9012, ,",
    "1234, 5678, 5678, ,",
    "0, , 5678, scheduler_job-1234-run-9012-action-1,"
  })
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void ambiguousDatabricksWorkStaysOnDriver(
      String jobId, String parentRunId, String runId, String jobGroupId, String workloadId)
      throws Exception {
    SparkSession spark = newDatabricksSession("ambiguous-databricks-task");
    setDatabricksTask(spark, jobId, parentRunId, runId, null);
    spark.sparkContext().setLocalProperty("spark.jobGroup.id", jobGroupId);
    spark.sparkContext().setLocalProperty("spark.databricks.workload.id", workloadId);
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan root = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");
    assertEquals(root.getSpanId(), job.getParentId());
    assertTrue(root.getLinks().isEmpty());
    assertTrue(job.getLinks().isEmpty());
    assertNull(job.getTag("databricks_task_run_id"));
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void acceptsAValidatedDatabricksWorkloadWithoutJobGroupOrExplicitJobId() throws Exception {
    SparkSession spark = newDatabricksSession("databricks-workload-fallback");
    spark.sparkContext().setLocalProperty("spark.databricks.workload.id", "01-1234-9012");
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    assertTaskTrace(trace, new DatabricksParentContext("1234", "5678", "9012", 0));
    assertEquals("9012", onlySpan(trace, "spark.application").getTag("databricks_task_run_id"));
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "1")
  void idleSchedulerFinishesAtLastWorkAndLateJobsKeepTheParentIds() throws Exception {
    newDatabricksSession("idle-databricks-task");
    AbstractDatadogSparkListener listener = AbstractDatadogSparkListener.listener;
    assertNotNull(listener);
    Properties task = databricksTaskProperties();

    long start = System.currentTimeMillis() - 100;
    listener.onJobStart(jobStart(9001, start, task));
    listener.onJobEnd(new SparkListenerJobEnd(9001, start + 20, JobSucceeded$.MODULE$));

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan root = onlySpan(trace, "spark.application");
    assertEquals(MILLISECONDS.toNanos(20), root.getDurationNano());
    assertTaskTrace(trace, new DatabricksParentContext("1234", "5678", "9012", 0));

    long lateStart = System.currentTimeMillis();
    listener.onJobStart(jobStart(9002, lateStart, task));
    listener.onJobEnd(new SparkListenerJobEnd(9002, lateStart + 20, JobSucceeded$.MODULE$));
    stopCurrentSession();

    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    List<DDSpan> late = writer.get(1);
    assertEquals(1, late.size());
    DDSpan job = onlySpan(late, "spark.job");
    assertEquals(root.getTraceId(), job.getTraceId());
    assertEquals(root.getSpanId(), job.getParentId());
    assertTrue(job.getLinks().isEmpty());
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  @WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "1")
  void taskTraceFinishesWhenAnOpenLineageJobEndCallbackThrows() throws Exception {
    SparkSession spark = newDatabricksSession("throwing-openlineage-listener");
    spark.sparkContext().listenerBus().waitUntilEmpty(10_000);
    AbstractDatadogSparkListener listener = AbstractDatadogSparkListener.listener;
    assertNotNull(listener);
    listener.openLineageSparkListener =
        new SparkListener() {
          @Override
          public void onJobEnd(SparkListenerJobEnd jobEnd) {
            throw new IllegalStateException("test OpenLineage failure");
          }
        };
    long start = System.currentTimeMillis() - 100;
    listener.onJobStart(jobStart(9001, start, databricksTaskProperties()));
    SparkListenerJobEnd end = new SparkListenerJobEnd(9001, start + 20, JobSucceeded$.MODULE$);
    assertThrows(IllegalStateException.class, () -> listener.onJobEnd(end));

    // The idle flush must publish both spans without waiting for the Spark context to stop.
    List<DDSpan> trace = waitForSingleTrace();
    DDSpan root = onlySpan(trace, "spark.application");
    assertEquals(root.getSpanId(), onlySpan(trace, "spark.job").getParentId());
    assertEquals(MILLISECONDS.toNanos(20), root.getDurationNano());
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
  void reportsDriverFailureSeparatelyFromTheDatabricksTaskTrace() throws Exception {
    SparkSession spark = newSession("failed-databricks-driver", true, true);
    OpenlineageParentContext openlineageContext =
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new);
    spark.sparkContext().listenerBus().waitUntilEmpty(10_000);
    AbstractDatadogSparkListener listener = AbstractDatadogSparkListener.listener;
    assertNotNull(listener);
    long start = System.currentTimeMillis() - 100;
    listener.onJobStart(jobStart(9001, start, databricksTaskProperties()));
    listener.onJobEnd(new SparkListenerJobEnd(9001, start + 20, JobSucceeded$.MODULE$));
    listener.finishApplication(
        System.currentTimeMillis(), new IllegalStateException("test driver failure"), 0, null);
    stopCurrentSession();

    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    List<DDSpan> roots = spans(allReportedSpans(), "spark.application");
    assertEquals(2, roots.size());
    DDSpan driver =
        roots.stream()
            .filter(root -> root.getLinks().isEmpty())
            .findFirst()
            .orElseThrow(() -> new AssertionError("missing the driver failure span"));
    assertTrue(driver.isError());
    assertEquals("test driver failure", driver.getTag(DDTags.ERROR_MSG));
    DDSpan task = roots.stream().filter(root -> root != driver).findFirst().get();
    assertFalse(task.isError());
    assertEquals(openlineageContext.getParentRunId(), driver.getTag("openlineage_parent_run_id"));
    assertEquals(openlineageContext.getParentRunId(), task.getTag("openlineage_parent_run_id"));
    DatabricksParentContext external = new DatabricksParentContext("1234", "5678", "9012", 0);
    assertLink(task, external.getTraceId(), external.getSpanId());
  }

  private static Properties databricksTaskProperties() {
    Properties task = new Properties();
    task.setProperty("spark.databricks.job.id", "1234");
    task.setProperty("spark.databricks.job.parentRunId", "5678");
    task.setProperty("spark.databricks.job.runId", "9012");
    return task;
  }

  @Test
  @WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS, value = "true")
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

  private void assertOpenLineageMode(boolean enabled) throws Exception {
    RecordingSparkListener openLineageListener = new RecordingSparkListener();
    SparkConf forwardedConf = new SparkConf(false);
    InstanceStore.of(SparkListenerInterface.class).put("openLineageListener", openLineageListener);
    InstanceStore.of(SparkConf.class).put("openLineageSparkConf", forwardedConf);

    SparkSession spark = newSession("flag-mode-" + enabled, false, true);
    OpenlineageParentContext external =
        OpenlineageParentContext.from(spark.sparkContext().getConf())
            .orElseThrow(AssertionError::new);
    TestSparkComputation.generateTestSparkComputation(spark);
    stopCurrentSession();

    List<DDSpan> trace = waitForSingleTrace();
    DDSpan application = onlySpan(trace, "spark.application");
    DDSpan job = onlySpan(trace, "spark.job");
    List<DDSpan> stages = spans(trace, "spark.stage");
    List<String> runTags =
        Arrays.asList(Pattern.compile(";").split(forwardedConf.get("spark.openlineage.run.tags")));

    assertEquals(1, openLineageListener.applicationStarts.get());
    assertEquals(1, openLineageListener.applicationEnds.get());
    assertFalse(runTags.stream().anyMatch(tag -> tag.startsWith("_dd.trace_id:")));
    assertTrue(runTags.contains("_dd.ol_intake.emit_spans:false"));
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

  private SparkSession newDatabricksSession(String appName) {
    return newSession(appName, true, false);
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

  private static void assertTaskTrace(List<DDSpan> trace, DatabricksParentContext expected) {
    DDSpan root = onlySpan(trace, "spark.application");
    assertEquals(0, root.getParentId());
    assertNotEquals(expected.getTraceId(), root.getTraceId());
    assertEquals("1234", root.getTag("databricks_job_id"));
    assertEquals("5678", root.getTag("databricks_job_run_id"));
    assertLink(root, expected.getTraceId(), expected.getSpanId());
    for (DDSpan span : trace) {
      assertEquals(root.getTraceId(), span.getTraceId());
      if (span != root) {
        assertTrue(span.getLinks().isEmpty());
      }
    }
  }

  private static void setDatabricksTask(
      SparkSession spark, String jobId, String jobRunId, String taskRunId, String repairPayload) {
    spark.sparkContext().setLocalProperty("spark.databricks.job.id", jobId);
    spark.sparkContext().setLocalProperty("spark.databricks.job.parentRunId", jobRunId);
    spark.sparkContext().setLocalProperty("spark.databricks.job.runId", taskRunId);
    spark.sparkContext().setLocalProperty("unity.scope.data", repairPayload);
  }

  private static String encodedRepairAttempt(int attempt) {
    byte[] key = "jobRunAttemptNum".getBytes(StandardCharsets.UTF_8);
    byte[] value = Integer.toString(attempt).getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream payload = new ByteArrayOutputStream();
    payload.write(key, 0, key.length);
    payload.write(0x74);
    payload.write((value.length >>> 8) & 0xff);
    payload.write(value.length & 0xff);
    payload.write(value, 0, value.length);
    return Base64.getEncoder().encodeToString(payload.toByteArray());
  }

  private static SparkListenerJobStart jobStart(int jobId) {
    return jobStart(jobId, System.currentTimeMillis(), new Properties());
  }

  private static SparkListenerJobStart jobStart(int jobId, long time, Properties properties) {
    // Spark changed this constructor from scala.collection.Seq to immutable.Seq in Scala 2.13.
    // Reflection keeps this shared fixture binary-compatible with both Scala versions.
    try {
      for (Constructor<?> constructor : SparkListenerJobStart.class.getConstructors()) {
        if (constructor.getParameterCount() == 4) {
          return (SparkListenerJobStart)
              constructor.newInstance(
                  jobId, time, scala.collection.immutable.Nil$.MODULE$, properties);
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
