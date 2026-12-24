package datadog.trace.instrumentation.spark;

import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_DATABRICKS_INJECTED_PARENT_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS_ENABLED;
import static datadog.trace.api.config.TracerConfig.ID_GENERATION_STRATEGY;
import static datadog.trace.api.config.TracerConfig.TRACE_128_BIT_TRACEID_GENERATION_ENABLED;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTags;
import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.api.time.TimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanLink;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.spark.SparkConf;
import org.apache.spark.Success$;
import org.apache.spark.TaskState;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.AccumulableInfo;
import org.apache.spark.scheduler.JobFailed;
import org.apache.spark.scheduler.JobSucceeded$;
import org.apache.spark.scheduler.SparkListenerApplicationStart;
import org.apache.spark.scheduler.SparkListenerExecutorAdded;
import org.apache.spark.scheduler.SparkListenerExecutorMetricsUpdate;
import org.apache.spark.scheduler.SparkListenerJobEnd;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.SparkListenerStageCompleted;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import org.apache.spark.scheduler.SparkListenerTaskEnd;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.scheduler.TaskInfo;
import org.apache.spark.scheduler.TaskLocality;
import org.apache.spark.scheduler.cluster.ExecutorInfo;
import org.apache.spark.sql.execution.SQLExecution;
import org.apache.spark.sql.execution.SparkPlanInfo;
import org.apache.spark.sql.execution.metric.SQLMetricInfo;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionEnd;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionStart;
import org.apache.spark.sql.streaming.SinkProgress;
import org.apache.spark.sql.streaming.SourceProgress;
import org.apache.spark.sql.streaming.StateOperatorProgress;
import org.apache.spark.sql.streaming.StreamingQueryListener;
import org.apache.spark.sql.streaming.StreamingQueryProgress;
import org.apache.spark.storage.RDDInfo;
import org.apache.spark.util.AccumulatorV2;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import scala.Option;
import scala.Tuple4;
import scala.collection.JavaConverters;
import scala.collection.Seq;

/** Per-Databricks-task-run {@code spark.application} spans, driven by synthetic Spark events. */
@WithConfig(key = DATA_JOBS_ENABLED, value = "true")
@WithConfig(key = DATA_JOBS_DATABRICKS_INJECTED_PARENT_ENABLED, value = "false")
@WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
@WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "30")
class DatabricksTaskRunListenerTest extends AbstractInstrumentationTest {
  private static final String JOB_ID = "1234";
  private static final String JOB_RUN_ID = "5678";
  private static final String TASK_RUN_ID = "9012";
  private static final long TIMEOUT_MS = 30_000L;
  private static final String INJECTED_PREFIX = "spark.datadog.databricks.";

  private final TestClock clock = new TestClock();

  // ---------------------------------------------------------------------------------------------
  // Case 1: shape and link
  // ---------------------------------------------------------------------------------------------

  @Test
  void taskRunApplicationIsLinkedRootOfSqlAndJobSpans() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 1L);

    sqlStart(listener, 1L, 100_000);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, props, 1));
    at(100_500);
    listener.onStageSubmitted(stageSubmitted(1, 100_500, props));
    at(101_000);
    listener.onStageCompleted(stageCompleted(1, 101_000));
    listener.onJobEnd(jobSucceeded(1, 101_000));
    sqlEnd(listener, 1L, 101_500);

    listener.sweepIdleDatabricksTaskRuns(101_500 + TIMEOUT_MS);
    writer.waitForTraces(2);

    List<DDSpan> all = allReportedSpans();
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan app = onlySpan(all, "spark.application");
    DDSpan sql = onlySpan(all, "spark.sql");
    DDSpan job = onlySpan(all, "spark.job");

    assertEquals(0, app.getParentId());
    assertNotEquals(task.getTraceId(), app.getTraceId());
    assertLink(app, task);
    assertEquals(app.getTraceId(), sql.getTraceId());
    assertEquals(app.getSpanId(), sql.getParentId());
    assertEquals(app.getTraceId(), job.getTraceId());
    assertEquals(sql.getSpanId(), job.getParentId());
    assertEquals("databricks_task_run", app.getTag("_dd.spark.application_scope"));
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    // As before this change, a spark.job nested under spark.sql carries no Databricks tags
    for (DDSpan span : new DDSpan[] {app, sql}) {
      String op = span.getOperationName().toString();
      assertEquals(JOB_ID, span.getTag("databricks_job_id"), op);
      assertEquals(JOB_RUN_ID, span.getTag("databricks_job_run_id"), op);
      assertEquals(TASK_RUN_ID, span.getTag("databricks_task_run_id"), op);
    }
    assertTrue(app.getLinks().size() == 1 && job.getLinks().isEmpty());

    listener.finishApplication(200_000, null, 0, null);
  }

  @Test
  void everyTaskRunCarriesTheApplicationTags() throws Exception {
    SparkConf conf =
        new SparkConf(false)
            .set("spark.databricks.sparkContextId", "ctx")
            .set("spark.master", "local[2]")
            .set("spark.my.password", "hunter2");
    TestListener listener = new TestListener(conf, clock.source);
    listener.onApplicationStart(applicationStart("databricks-app"));
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "1"));
    runJob(listener, 2, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "2"));

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> apps = spans(allReportedSpans(), "spark.application");
    assertEquals(2, apps.size());
    for (DDSpan app : apps) {
      Object taskRun = app.getTag("databricks_task_run_id");
      assertEquals("databricks-app", app.getTag("application_name"), "run " + taskRun);
      assertEquals("some_user", app.getTag("spark_user"), "run " + taskRun);
      assertEquals("local[2]", app.getTag("config.spark_master"), "run " + taskRun);
      assertEquals("[redacted]", app.getTag("config.spark_my_password"), "run " + taskRun);
    }

    listener.finishApplication(200_000, null, 0, null);
  }

  @Test
  void applicationTagsPickUpAnApplicationStartAfterTheFirstRun() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "1"));
    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);

    listener.onApplicationStart(applicationStart("late-start"));
    runJob(listener, 2, 200_000, 201_000, taskProps(JOB_ID, JOB_RUN_ID, "2"));
    listener.sweepIdleDatabricksTaskRuns(201_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> apps = spans(allReportedSpans(), "spark.application");
    assertEquals(2, apps.size());
    for (DDSpan app : apps) {
      Object expected = "2".equals(app.getTag("databricks_task_run_id")) ? "late-start" : null;
      assertEquals(expected, app.getTag("application_name"));
    }

    listener.finishApplication(300_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 2: built at close, start/finish from activity
  // ---------------------------------------------------------------------------------------------

  @Test
  void applicationIsBuiltAtCloseAndSpansFirstToLastActivity() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 7L);

    // The SQL execution starts before its first job, so it is the first activity.
    sqlStart(listener, 7L, 99_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 7L, 102_000);

    writer.waitForTraces(1);
    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());
    assertFalse(spans(allReportedSpans(), "spark.job").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(102_000 + TIMEOUT_MS);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals(MILLISECONDS.toNanos(99_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(102_000 - 99_000), app.getDurationNano());

    listener.finishApplication(200_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 3: idle boundary, heartbeat throttle
  // ---------------------------------------------------------------------------------------------

  @Test
  void closesExactlyAtIdleTimeout() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS - 1);
    assertEquals(1, writer.size());
    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(200_000, null, 0, null);
  }

  @Test
  void heartbeatsSweepAtMostOncePerThrottleInterval() throws Exception {
    TestListener listener = databricksListener(clock);
    // onJobEnd sweeps at 101_000.
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    // 24s after the last sweep: sweeps, but the run is only 24s idle.
    at(125_000);
    listener.onExecutorMetricsUpdate(heartbeat());
    // 30s idle, but only 6s after the last sweep (interval is 7.5s): skipped.
    at(131_000);
    listener.onExecutorMetricsUpdate(heartbeat());
    assertEquals(1, writer.size());
    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());

    // 7.5s after the last sweep: sweeps and closes.
    at(132_500);
    listener.onExecutorMetricsUpdate(heartbeat());
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(200_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 4: busy run (open SQL execution)
  // ---------------------------------------------------------------------------------------------

  @Test
  void openSqlExecutionKeepsRunOpen() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 3L);
    sqlStart(listener, 3L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 2 * TIMEOUT_MS);
    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());

    sqlEnd(listener, 3L, 162_000);
    writer.waitForTraces(1);
    listener.sweepIdleDatabricksTaskRuns(162_000 + TIMEOUT_MS - 1);
    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(162_000 + TIMEOUT_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(62_000), app.getDurationNano());

    listener.finishApplication(300_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 5: an unattributed SQL execution does not hold a run open
  // ---------------------------------------------------------------------------------------------

  @Test
  void unattributedSqlStartDoesNotHoldTheRun() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);
    // No job yet maps this execution to a run.
    sqlStart(listener, 9L, 101_000);

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS - 1);
    assertTrue(spans(allReportedSpans(), "spark.application").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(400_000, null, 0, null);
  }

  @Test
  void runningStreamingSqlExecutionDoesNotHoldTheRun() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);
    // A micro-batch of a stream on the same driver, still running
    Properties stream = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 7L);
    stream.setProperty("sql.streaming.queryId", UUID.randomUUID().toString());
    stream.setProperty("streaming.sql.batchId", "0");
    sqlStart(listener, 7L, 102_000);
    listener.onJobStart(jobStart(2, 102_000, stream, 20));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(400_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 6: late job after the run closed
  // ---------------------------------------------------------------------------------------------

  @Test
  void jobAfterCloseUsesLegacyParentAndIsTaggedLate() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    runJob(listener, 1, 100_000, 101_000, props);
    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(2);

    runJob(listener, 2, 200_000, 201_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(3);

    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan late =
        spans(allReportedSpans(), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(200_000))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(task.getTraceId(), late.getTraceId());
    assertEquals(task.getSpanId(), late.getParentId());
    assertEquals(Boolean.TRUE, late.getTag("_dd.spark.late_to_task_run"));

    // A SQL execution that starts after the close gets its own spark.sql span under the task
    Properties lateSql = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 2L);
    sqlStart(listener, 2L, 202_000);
    runJob(listener, 3, 202_000, 203_000, lateSql);
    sqlEnd(listener, 2L, 203_500);
    writer.waitForTraces(4);

    DDSpan sql = onlySpan(allReportedSpans(), "spark.sql");
    DDSpan sqlJob =
        spans(allReportedSpans(), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(202_000))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(task.getTraceId(), sql.getTraceId());
    assertEquals(task.getSpanId(), sql.getParentId());
    assertEquals(Boolean.TRUE, sql.getTag("_dd.spark.late_to_task_run"));
    assertEquals(sql.getSpanId(), sqlJob.getParentId());
    assertEquals(Boolean.TRUE, sqlJob.getTag("_dd.spark.late_to_task_run"));

    listener.finishApplication(300_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(), "spark.application").size());
  }

  // ---------------------------------------------------------------------------------------------
  // Case 7: two task runs
  // ---------------------------------------------------------------------------------------------

  @Test
  void eachTaskRunGetsItsOwnLinkedApplication() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "9012"));
    runJob(listener, 2, 102_000, 103_000, taskProps(JOB_ID, JOB_RUN_ID, "9013"));
    listener.sweepIdleDatabricksTaskRuns(103_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> all = allReportedSpans();
    List<DDSpan> apps = spans(all, "spark.application");
    assertEquals(2, apps.size());
    DDSpan first = appForTaskRun(apps, "9012");
    DDSpan second = appForTaskRun(apps, "9013");
    assertNotEquals(first.getTraceId(), second.getTraceId());
    for (DDSpan app : apps) {
      String taskRunId = String.valueOf(app.getTag("databricks_task_run_id"));
      DatabricksParentContext task = taskContext(taskRunId);
      assertEquals(0, app.getParentId());
      assertLink(app, task);
      DDSpan job =
          spans(all, "spark.job").stream()
              .filter(j -> j.getTraceId().equals(app.getTraceId()))
              .findFirst()
              .orElseThrow(AssertionError::new);
      assertEquals(app.getSpanId(), job.getParentId());
      assertEquals(taskRunId, job.getTag("databricks_task_run_id"));
    }

    listener.finishApplication(300_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 8: rollups
  // ---------------------------------------------------------------------------------------------

  @Test
  void failedJobErrorsTheRunApplication() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, props));
    at(101_000);
    listener.onJobEnd(jobFailed(1, 101_000, "boom"));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    assertTrue(app.isError());
    assertEquals("Spark Application Failed", app.getTag(DDTags.ERROR_TYPE));
    assertEquals("boom", app.getTag(DDTags.ERROR_MSG));

    listener.finishApplication(300_000, null, 0, null);
  }

  @Test
  void cancelledJobDoesNotErrorTheRunApplication() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, props));
    at(101_000);
    listener.onJobEnd(jobFailed(1, 101_000, "Job 1 cancelled by the user"));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    assertFalse(app.isError());
    assertNull(app.getTag(DDTags.ERROR_TYPE));

    listener.finishApplication(300_000, null, 0, null);
  }

  @Test
  void laterSuccessClearsTheRunFailure() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, props));
    at(101_000);
    listener.onJobEnd(jobFailed(1, 101_000, "boom"));
    runJob(listener, 2, 102_000, 103_000, props);

    DDSpan app = closeAndGetApplication(listener, 103_000, 2);
    assertFalse(app.isError());
    assertNull(app.getTag(DDTags.ERROR_TYPE));

    listener.finishApplication(300_000, null, 0, null);
  }

  @Test
  void maxExecutorCountCoversOnlyTheOpenRun() throws Exception {
    TestListener listener = databricksListener(clock);
    at(90_000);
    listener.onExecutorAdded(executorAdded(90_000, "1", 4));
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, props));
    listener.onExecutorAdded(executorAdded(100_100, "2", 4));
    at(101_000);
    listener.onJobEnd(jobSucceeded(1, 101_000));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    assertEquals(2L, metric(app, "spark.max_executor_count"));

    // Executors added after the close do not reach the closed run.
    listener.onExecutorAdded(executorAdded(140_000, "3", 4));
    listener.finishApplication(300_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(), "spark.application").size());
    assertEquals(2L, metric(app, "spark.max_executor_count"));
  }

  @Test
  void taskMetricsReachTheRunApplication() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, props, 1));
    at(100_100);
    listener.onStageSubmitted(stageSubmitted(1, 100_100, props));
    at(100_900);
    listener.onTaskEnd(taskEnd(1, 100_200, 100_900, 1_234));
    at(101_000);
    listener.onStageCompleted(stageCompleted(1, 101_000));
    listener.onJobEnd(jobSucceeded(1, 101_000));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    assertEquals(1_234L, metric(app, "spark.executor_run_time"));
    assertEquals(1L, metric(app, "spark.task_completed_count"));

    listener.finishApplication(300_000, null, 0, null);
  }

  @Test
  void sharedStageMetricsFollowTheRunThatParentedItsSpan() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties propsA = taskProps(JOB_ID, JOB_RUN_ID, "9012");
    Properties propsB = taskProps(JOB_ID, JOB_RUN_ID, "9013");
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, propsA, 1));
    at(100_100);
    listener.onStageSubmitted(stageSubmitted(1, 100_100, propsA));
    at(100_200);
    // job 2 of the other run also lists stage 1, overwriting its job mapping
    listener.onJobStart(jobStart(2, 100_200, propsB, 1));
    at(100_900);
    listener.onTaskEnd(taskEnd(1, 100_300, 100_900, 1_234));
    at(101_000);
    listener.onStageCompleted(stageCompleted(1, 101_000));
    listener.onJobEnd(jobSucceeded(1, 101_000));
    listener.onJobEnd(jobSucceeded(2, 101_000));
    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> apps = spans(allReportedSpans(), "spark.application");
    assertEquals(2, apps.size());
    DDSpan a = appForTaskRun(apps, "9012");
    DDSpan b = appForTaskRun(apps, "9013");
    assertEquals(1_234L, metric(a, "spark.executor_run_time"));
    assertEquals(1L, metric(a, "spark.task_completed_count"));
    Object bRunTime = b.getTag("spark.executor_run_time");
    assertTrue(bRunTime == null || ((Number) bRunTime).longValue() == 0L, "B got " + bRunTime);

    listener.finishApplication(300_000, null, 0, null);
  }

  @Test
  void sharedStageMetricsGoToTheHoldingJobsRunWhenTheOwnerClosedFirst() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties propsA = taskProps(JOB_ID, JOB_RUN_ID, "9012");
    Properties propsB = taskProps(JOB_ID, JOB_RUN_ID, "9013");
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, propsA, 1));
    at(100_100);
    listener.onStageSubmitted(stageSubmitted(1, 100_100, propsA));
    at(100_200);
    listener.onJobStart(jobStart(2, 100_200, propsB, 1));
    at(101_000);
    listener.onJobEnd(jobSucceeded(1, 101_000));
    // A has no job or SQL left, so it closes idle while job 2 and stage 1 are still open
    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    // job 1's chunk stays open until its stage completes, so only A's application is written
    writer.waitForTraces(1);

    long later = 101_000 + TIMEOUT_MS + 1_000;
    at(later);
    listener.onTaskEnd(taskEnd(1, later - 500, later, 1_234));
    listener.onStageCompleted(stageCompleted(1, later));
    listener.onJobEnd(jobSucceeded(2, later));
    listener.sweepIdleDatabricksTaskRuns(later + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> apps = spans(allReportedSpans(), "spark.application");
    assertEquals(2, apps.size());
    DDSpan a = appForTaskRun(apps, "9012");
    DDSpan b = appForTaskRun(apps, "9013");
    assertEquals("idle", a.getTag("_dd.spark.run_close_reason"));
    assertEquals(1_234L, metric(b, "spark.executor_run_time"));
    assertEquals(1L, metric(b, "spark.task_completed_count"));
    Object aRunTime = a.getTag("spark.executor_run_time");
    assertTrue(aRunTime == null || ((Number) aRunTime).longValue() == 0L, "A got " + aRunTime);

    listener.finishApplication(400_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 10: shutdown
  // ---------------------------------------------------------------------------------------------

  @Test
  void shutdownClosesOpenRunsAtLastActivity() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    listener.finishApplication(105_000, null, 0, null);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("shutdown", app.getTag("_dd.spark.run_close_reason"));
    assertEquals("databricks_task_run", app.getTag("_dd.spark.application_scope"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());
  }

  @Test
  void jobAfterFinishApplicationKeepsLegacyParent() throws Exception {
    TestListener listener = databricksListener(clock);
    listener.finishApplication(100_000, null, 0, null);

    runJob(listener, 1, 101_000, 102_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    List<DDSpan> all = allReportedSpans();
    assertTrue(spans(all, "spark.application").isEmpty());
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan job = onlySpan(all, "spark.job");
    assertEquals(task.getTraceId(), job.getTraceId());
    assertEquals(task.getSpanId(), job.getParentId());
    assertNull(job.getTag("_dd.spark.late_to_task_run"));
  }

  @Test
  void jobOfARunClosedAtShutdownIsTaggedLate() throws Exception {
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);
    listener.finishApplication(102_000, null, 0, null);
    writer.waitForTraces(2);

    runJob(listener, 2, 103_000, 104_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(3);

    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan late =
        spans(allReportedSpans(), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(103_000))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(task.getTraceId(), late.getTraceId());
    assertEquals(task.getSpanId(), late.getParentId());
    assertEquals(Boolean.TRUE, late.getTag("_dd.spark.late_to_task_run"));
    assertEquals(1, spans(allReportedSpans(), "spark.application").size());
  }

  @Test
  void tracerShutdownClosesOpenRunsBeforeTheWriterCloses() throws Exception {
    SpansWrittenBeforeClose ownWriter = new SpansWrittenBeforeClose();
    CoreTracer ownTracer = CoreTracer.builder().writer(ownWriter).strictTraceWrites(true).build();
    AgentTracer.TracerAPI sharedTracer = AgentTracer.get();
    TestListener listener;
    AgentTracer.forceRegister(ownTracer);
    try {
      listener = databricksListener(clock);
    } finally {
      AgentTracer.forceRegister(sharedTracer);
    }
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));

    // What the tracer's JVM shutdown hook runs when a Databricks job cluster stops
    ownTracer.close();

    DDSpan app = onlySpan(ownWriter.writtenBeforeClose, "spark.application");
    assertEquals("shutdown", app.getTag("_dd.spark.run_close_reason"));
  }

  // ---------------------------------------------------------------------------------------------
  // Case 11: stale (job without end and without open stage)
  // ---------------------------------------------------------------------------------------------

  @Test
  void runWithLostJobEndClosesAsStale() throws Exception {
    TestListener listener = databricksListener(clock);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID)));

    long staleAfter = Math.max(4 * TIMEOUT_MS, 3_600_000L);
    listener.sweepIdleDatabricksTaskRuns(100_000 + staleAfter - 1);
    assertEquals(0, writer.size());

    listener.sweepIdleDatabricksTaskRuns(100_000 + staleAfter);
    writer.waitForTraces(1);
    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(1, app.getDurationNano());

    listener.finishApplication(100_000 + staleAfter + 1, null, 0, null);
    assertEquals(1, spans(allReportedSpans(), "spark.application").size());
  }

  @Test
  void lateJobInAnOpenSqlExecutionOfAStaleRunKeepsItsSqlParentAndIsTaggedLate() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 4L);
    sqlStart(listener, 4L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);

    // The open SQL execution keeps the run busy, so it can only close as stale
    long staleAfter = Math.max(4 * TIMEOUT_MS, 3_600_000L);
    listener.sweepIdleDatabricksTaskRuns(101_000 + staleAfter);
    writer.waitForTraces(1);
    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));

    long lateStart = 101_000 + staleAfter + 1_000;
    runJob(listener, 2, lateStart, lateStart + 1_000, props);
    sqlEnd(listener, 4L, lateStart + 2_000);
    writer.waitForTraces(2);

    DDSpan sql = onlySpan(allReportedSpans(), "spark.sql");
    DDSpan late =
        spans(allReportedSpans(), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(lateStart))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(app.getTraceId(), sql.getTraceId());
    assertEquals(sql.getTraceId(), late.getTraceId());
    assertEquals(sql.getSpanId(), late.getParentId());
    assertEquals(Boolean.TRUE, late.getTag("_dd.spark.late_to_task_run"));

    listener.finishApplication(lateStart + 3_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(), "spark.application").size());
  }

  // ---------------------------------------------------------------------------------------------
  // Case 12: eviction at the run cap
  // ---------------------------------------------------------------------------------------------

  @Test
  void oldestRunIsEvictedAndFinishedWhenTheCapIsReached() throws Exception {
    TestListener listener = databricksListener(clock);
    at(100_000);
    // Jobs are left open so no job chunk is written; only the evicted run's span reaches the
    // writer.
    for (int i = 0; i <= 5000; i++) {
      listener.onJobStart(jobStart(i, 100_000 + i, taskProps(JOB_ID, JOB_RUN_ID, "task-" + i)));
    }
    writer.waitForTraces(1);

    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    DatabricksParentContext task = taskContext("task-0");
    assertEquals("evicted", app.getTag("_dd.spark.run_close_reason"));
    assertEquals("task-0", app.getTag("databricks_task_run_id"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertLink(app, task);

    // Finishing would close 5000 runs; end the application without emitting them.
    markApplicationEnded(listener);
  }

  @Test
  void jobOverTheJobSpanCapOpensNoRun() throws Exception {
    TestListener listener = databricksListener(clock);
    at(100_000);
    // Jobs are left open so jobSpans exceeds its cap of 5000.
    for (int i = 0; i <= 5000; i++) {
      listener.onJobStart(jobStart(i, 100_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID)));
    }
    listener.onJobStart(jobStart(5001, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "over-cap")));

    listener.finishApplication(105_000, null, 0, null);
    writer.waitForTraces(1);

    DDSpan app = onlySpan(allReportedSpans(), "spark.application");
    assertEquals(TASK_RUN_ID, app.getTag("databricks_task_run_id"));
  }

  @Test
  void sqlExecutionsWithLostEndsAreBoundedOldestFirst() throws Exception {
    TestListener listener = databricksListener(clock);
    int lost = 5100;
    // Each execution's job ends but its SQLExecutionEnd is never delivered; the run stays active.
    for (int i = 0; i < lost; i++) {
      long t = 100_000 + i;
      sqlStart(listener, i, t);
      runJob(listener, i, t, t, withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), i));
    }

    for (String name : SQL_EXECUTION_MAPS) {
      Map<Long, ?> map = sqlExecutionMap(listener, name);
      assertEquals(5000, map.size(), name);
      assertFalse(map.containsKey((long) lost - 5000 - 1), name + " keeps an evicted execution");
      assertTrue(map.containsKey((long) lost - 1), name + " lost the newest execution");
    }

    // A live execution started last still finishes its span and reaches its run
    long live = lost;
    long liveStart = 100_000 + lost;
    sqlStart(listener, live, liveStart);
    runJob(
        listener,
        lost,
        liveStart,
        liveStart,
        withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), live));
    DDSpan sqlSpan = (DDSpan) sqlExecutionMap(listener, "sqlSpans").get(live);
    DatabricksTaskRun run =
        (DatabricksTaskRun) sqlExecutionMap(listener, "sqlToDatabricksTaskRun").get(live);
    assertFalse(sqlSpan.isFinished());

    sqlEnd(listener, live, liveStart + 500);

    assertTrue(sqlSpan.isFinished());
    assertEquals(
        MILLISECONDS.toNanos(liveStart + 500), sqlSpan.getStartTime() + sqlSpan.getDurationNano());
    assertEquals(liveStart + 500, run.lastActivityMs());
    for (String name : SQL_EXECUTION_MAPS) {
      assertFalse(sqlExecutionMap(listener, name).containsKey(live), name);
    }

    // Finishing would close the run with its unfinished orphaned spans; end without emitting.
    markApplicationEnded(listener);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 13: streaming keeps the legacy batch root
  // ---------------------------------------------------------------------------------------------

  @Test
  void streamingJobsOpenNoRun() throws Exception {
    TestListener listener = databricksListener(clock);
    UUID queryId = UUID.randomUUID();
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    props.setProperty("sql.streaming.queryId", queryId.toString());
    props.setProperty("streaming.sql.batchId", "0");
    runJob(listener, 1, 100_000, 101_000, props);
    listener.onOtherEvent(
        new StreamingQueryListener.QueryProgressEvent(
            new StreamingQueryProgress(
                queryId,
                UUID.randomUUID(),
                "query",
                "2024-01-01T00:00:00.000Z",
                0L,
                Collections.<String, Long>emptyMap(),
                Collections.<String, String>emptyMap(),
                new StateOperatorProgress[0],
                new SourceProgress[0],
                new SinkProgress("sink"))));
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 4 * TIMEOUT_MS);
    listener.finishApplication(300_000, null, 0, null);

    List<DDSpan> all = allReportedSpans();
    assertTrue(spans(all, "spark.application").isEmpty());
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan batch = onlySpan(all, "spark.streaming_batch");
    DDSpan job = onlySpan(all, "spark.job");
    assertEquals(0, batch.getParentId());
    assertLink(batch, task);
    assertEquals(batch.getSpanId(), job.getParentId());
    assertNull(batch.getTag("_dd.spark.application_scope"));
  }

  // ---------------------------------------------------------------------------------------------
  // Case 14: incomplete Databricks IDs keep the legacy shape
  // ---------------------------------------------------------------------------------------------

  @Test
  void incompleteIdsKeepLegacyShape() throws Exception {
    TestListener listener = databricksListener(clock);
    Properties props = new Properties();
    props.setProperty("spark.databricks.job.parentRunId", JOB_RUN_ID);
    runJob(listener, 1, 100_000, 101_000, props);
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 4 * TIMEOUT_MS);
    listener.finishApplication(300_000, null, 0, null);

    List<DDSpan> all = allReportedSpans();
    assertTrue(spans(all, "spark.application").isEmpty());
    DDSpan job = onlySpan(all, "spark.job");
    assertEquals(0, job.getParentId());
    assertTrue(job.getLinks().isEmpty());
    assertEquals(JOB_RUN_ID, job.getTag("databricks_job_run_id"));
    assertNull(job.getTag("_dd.spark.late_to_task_run"));
  }

  // ---------------------------------------------------------------------------------------------
  // Case 15: flags
  // ---------------------------------------------------------------------------------------------

  @Test
  void withoutFlagsDatabricksJobsKeepLegacyParent() throws Exception {
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "false");
    injectSysConfig(DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, "false");
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 4 * TIMEOUT_MS);
    listener.finishApplication(300_000, null, 0, null);

    List<DDSpan> all = allReportedSpans();
    assertTrue(spans(all, "spark.application").isEmpty());
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan job = onlySpan(all, "spark.job");
    assertEquals(task.getTraceId(), job.getTraceId());
    assertEquals(task.getSpanId(), job.getParentId());
    assertNull(job.getTag("_dd.spark.late_to_task_run"));
  }

  @Test
  void experimentalFlagAloneEnablesTaskRunApplications() throws Exception {
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "false");
    injectSysConfig(DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, "true");
    TestListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan job = onlySpan(allReportedSpans(), "spark.job");
    assertEquals(0, app.getParentId());
    assertLink(app, task);
    assertEquals(app.getSpanId(), job.getParentId());
    assertEquals(app.getTraceId(), job.getTraceId());

    listener.finishApplication(300_000, null, 0, null);
  }

  // Injected parents are independent of the span-links and experimental flags.

  @ParameterizedTest
  @EnumSource(ParentMode.class)
  void injectedChildrenFollowLinkModeAndCarryNotebookTags(ParentMode mode) throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    Properties props = withSql(taskProps("42", JOB_RUN_ID, "1"), 1L);
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 1L, 101_500);
    // A job without SQL must also get the injected parent and tags.
    runJob(listener, 2, 102_000, 103_000, propsWithoutSql(props));
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(mode == ParentMode.LEGACY ? 2 : 3);

    List<DDSpan> all = allReportedSpans();
    DatabricksParentContext root = new DatabricksParentContext("44", "55", "66", 0);
    DDSpan sql = onlySpan(all, "spark.sql");
    List<DDSpan> jobs = spans(all, "spark.job");
    DDSpan top = mode == ParentMode.LEGACY ? sql : onlySpan(all, "spark.application");
    if (mode == ParentMode.LEGACY) {
      assertEquals(root.getTraceId(), top.getTraceId());
      assertEquals(root.getSpanId(), top.getParentId());
      assertTrue(top.getLinks().isEmpty());
      assertTrue(spans(all, "spark.application").isEmpty());
    } else {
      assertNotEquals(root.getTraceId(), top.getTraceId());
      assertEquals(0L, top.getParentId());
      assertLink(top, root);
      assertEquals("databricks_notebook_run", top.getTag("_dd.spark.application_scope"));
      assertEquals(top.getSpanId(), sql.getParentId());
    }
    assertEquals(sql.getSpanId(), jobs.get(0).getParentId());
    assertEquals(
        mode == ParentMode.LEGACY ? root.getSpanId() : top.getSpanId(), jobs.get(1).getParentId());
    for (DDSpan span : all) {
      if (!"spark.stage".contentEquals(span.getOperationName())) {
        assertEquals(top.getTraceId(), span.getTraceId());
        assertNotebookTags(span, "42", "77");
      }
    }
  }

  @ParameterizedTest
  @EnumSource(ParentMode.class)
  void parallelChildrenKeepTheirOwnContexts(ParentMode mode) throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    Properties first = taskProps("42", JOB_RUN_ID, "1");
    Properties second = taskProps("43", JOB_RUN_ID, "1");
    second.setProperty(INJECTED_PREFIX + "root_job_id", "444");
    second.setProperty(INJECTED_PREFIX + "root_job_run_id", "555");
    second.setProperty(INJECTED_PREFIX + "root_task_run_id", "666");
    second.setProperty(INJECTED_PREFIX + "run_id", "777");
    listener.onJobStart(jobStart(1, 100_000, first));
    listener.onJobStart(jobStart(2, 100_100, second));
    listener.onJobEnd(jobSucceeded(2, 101_000));
    listener.onJobEnd(jobFailed(1, 101_500, "child failed"));
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(mode == ParentMode.LEGACY ? 2 : 4);

    List<DDSpan> all = allReportedSpans();
    if (mode != ParentMode.LEGACY) {
      List<DDSpan> applications = spans(all, "spark.application");
      assertEquals(2, applications.size());
      assertNotEquals(applications.get(0).getTraceId(), applications.get(1).getTraceId());
    }
    for (String workflow : Arrays.asList("42", "43")) {
      boolean isFirst = workflow.equals("42");
      DatabricksParentContext root =
          isFirst
              ? new DatabricksParentContext("44", "55", "66", 0)
              : new DatabricksParentContext("444", "555", "666", 0);
      List<DDSpan> child =
          all.stream()
              .filter(s -> workflow.equals(s.getTag("databricks_notebook_workflow_job_id")))
              .collect(Collectors.toList());
      assertEquals(mode == ParentMode.LEGACY ? 1 : 2, child.size());
      DDSpan top = onlySpan(child, mode == ParentMode.LEGACY ? "spark.job" : "spark.application");
      if (mode == ParentMode.LEGACY) {
        assertEquals(root.getTraceId(), top.getTraceId());
        assertEquals(root.getSpanId(), top.getParentId());
        assertTrue(top.getLinks().isEmpty());
      } else {
        assertNotEquals(root.getTraceId(), top.getTraceId());
        assertEquals(0L, top.getParentId());
        assertLink(top, root);
      }
      assertEquals(isFirst, top.isError());
      if (isFirst) {
        assertEquals("child failed", top.getTag(DDTags.ERROR_MSG));
      }
      for (DDSpan span : child) {
        assertEquals(top.getTraceId(), span.getTraceId());
        assertEquals(isFirst, span.isError());
        assertEquals(isFirst ? "77" : "777", span.getTag("databricks_notebook_run_id"));
        assertEquals(isFirst ? "44" : "444", span.getTag("databricks_job_id"));
      }
    }
  }

  @ParameterizedTest
  @EnumSource(ParentMode.class)
  void injectedChildrenPreserveGenericRunUrl(ParentMode mode) throws Exception {
    configureParentMode(mode, true);
    SparkConf conf =
        new SparkConf(false)
            .set("spark.databricks.sparkContextId", "ctx")
            .set("spark.databricks.workspaceUrl", "workspace.example.com");
    TestListener listener = new TestListener(conf, clock.source);
    Properties props = withSql(taskProps("42", JOB_RUN_ID, "1"), 1L);
    String runUrl = "https://workspace.example.com/custom/run?view=output#child";
    props.setProperty("spark.datadog.tags.databricks_run_url", runUrl);
    // Obsolete URL inputs must not override the notebook-supplied tag or add a root URL.
    props.setProperty(INJECTED_PREFIX + "org_id", "99");
    props.remove(INJECTED_PREFIX + "run_id");
    props.remove(INJECTED_PREFIX + "parent_run_id");
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 1L, 101_500);
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(mode == ParentMode.LEGACY ? 1 : 2);
    List<DDSpan> all = allReportedSpans();
    DDSpan top = onlySpan(all, mode == ParentMode.LEGACY ? "spark.sql" : "spark.application");
    assertEquals(runUrl, top.getTag("databricks_run_url"));
    for (DDSpan span : all) {
      assertNull(span.getTag("databricks_root_run_url"));
      assertNull(span.getTag("databricks_notebook_run_id"));
      assertNull(span.getTag("databricks_notebook_parent_run_id"));
    }
    assertEquals("44", onlySpan(all, "spark.sql").getTag("databricks_job_id"));
  }

  @ParameterizedTest
  @MethodSource("missingNativeTaskIds")
  void missingNativeTaskIdUsesNotebookRunIdentity(ParentMode mode, boolean runIdMatchesParent)
      throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    Properties first = taskProps("42", JOB_RUN_ID, "1");
    Properties second = taskProps("42", JOB_RUN_ID, "1");
    for (Properties props : Arrays.asList(first, second)) {
      if (runIdMatchesParent) {
        props.setProperty("spark.databricks.job.runId", JOB_RUN_ID);
      } else {
        props.remove("spark.databricks.job.runId");
      }
    }
    second.setProperty(INJECTED_PREFIX + "run_id", "78");
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, withSql(first, 1L));
    sqlEnd(listener, 1L, 101_500);
    runJob(listener, 2, 102_000, 103_000, propsWithoutSql(first));
    runJob(listener, 3, 104_000, 105_000, second);
    listener.finishApplication(200_000, null, 0, null);
    DatabricksParentContext root = new DatabricksParentContext("44", "55", "66", 0);
    writer.waitForTraces(3);
    assertNotEquals(root.getTraceId(), onlySpan(allReportedSpans(), "spark.sql").getTraceId());
    writer.waitForTraces(5);

    List<DDSpan> all = allReportedSpans();
    List<DDSpan> applications = spans(all, "spark.application");
    assertEquals(2, applications.size());
    assertNotEquals(applications.get(0).getTraceId(), applications.get(1).getTraceId());
    for (String runId : Arrays.asList("77", "78")) {
      List<DDSpan> child =
          all.stream()
              .filter(span -> runId.equals(span.getTag("databricks_notebook_run_id")))
              .collect(Collectors.toList());
      DDSpan app = onlySpan(child, "spark.application");
      assertEquals(0L, app.getParentId());
      assertNotEquals(root.getTraceId(), app.getTraceId());
      assertLink(app, root);
      assertEquals("databricks_notebook_run", app.getTag("_dd.spark.application_scope"));
      assertEquals(runId.equals("77") ? 2 : 1, spans(child, "spark.job").size());
      for (DDSpan span : child) {
        assertEquals(app.getTraceId(), span.getTraceId());
        assertNotebookTags(span, "42", runId);
      }
      if (runId.equals("77")) {
        assertEquals(app.getSpanId(), onlySpan(child, "spark.sql").getParentId());
      }
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = ParentMode.class,
      names = {"SPAN_LINKS", "EXPERIMENTAL"})
  void missingNativeTaskIdWithFlagOffDoesNotReadInjectedProperties(ParentMode mode)
      throws Exception {
    configureParentMode(mode, false);
    Properties props = spy(withSql(taskProps("42", JOB_RUN_ID, "1"), 1L));
    props.remove("spark.databricks.job.runId");
    TestListener listener = notebookListener();
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 1L, 101_500);
    props.remove(SQLExecution.EXECUTION_ID_KEY());
    runJob(listener, 2, 102_000, 103_000, props);
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(2);
    verify(props, never()).getProperty(startsWith(INJECTED_PREFIX));
    List<DDSpan> all = allReportedSpans();
    assertTrue(spans(all, "spark.application").isEmpty());
    DDSpan sql = onlySpan(all, "spark.sql");
    assertEquals("42", sql.getTag("databricks_job_id"));
    for (DDSpan span : spans(all, "spark.job")) {
      assertEquals(
          span.getParentId() == sql.getSpanId() ? null : "42", span.getTag("databricks_job_id"));
      assertNull(span.getTag("databricks_notebook_run_id"));
    }
  }

  private static Stream<Arguments> missingNativeTaskIds() {
    return Stream.of(ParentMode.SPAN_LINKS, ParentMode.EXPERIMENTAL)
        .flatMap(mode -> Stream.of(false, true).map(matches -> Arguments.of(mode, matches)));
  }

  @ParameterizedTest
  @MethodSource("unidentifiableChildren")
  void unidentifiableInjectedChildrenMatchFlagOff(ParentMode mode, String scenario)
      throws Exception {
    Properties props = taskProps("42", JOB_RUN_ID, "1");
    props.remove("spark.databricks.job.runId");
    if (scenario.equals("no-job")) {
      props.remove("spark.databricks.job.id");
    } else if (scenario.equals("missing-run")) {
      props.remove(INJECTED_PREFIX + "run_id");
    } else {
      props.setProperty(INJECTED_PREFIX + "run_id", scenario.equals("empty-run") ? "" : "invalid");
    }
    assertEquals(
        unidentifiableNotebookSpans(mode, false, props),
        unidentifiableNotebookSpans(mode, true, props));
  }

  private static Stream<Arguments> unidentifiableChildren() {
    return Stream.of(ParentMode.SPAN_LINKS, ParentMode.EXPERIMENTAL)
        .flatMap(mode ->
            Stream.of("missing-run", "empty-run", "invalid-run", "no-job")
                .map(scenario -> Arguments.of(mode, scenario)));
  }

  @ParameterizedTest
  @MethodSource("notebookPaths")
  void injectedNotebookPathUsesNativeOnlyWhenNonEmpty(ParentMode mode, String nativePath)
      throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    Properties props = withSql(taskProps("42", JOB_RUN_ID, "1"), 1L);
    props.setProperty("spark.datadog.tags.notebook_path", "/helper/child");
    if (nativePath == null) {
      props.remove("spark.databricks.notebook.path");
    } else {
      props.setProperty("spark.databricks.notebook.path", nativePath);
    }
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 1L, 101_500);
    runJob(listener, 2, 102_000, 103_000, propsWithoutSql(props));
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(mode == ParentMode.LEGACY ? 2 : 3);
    String expected = nativePath == null || nativePath.isEmpty() ? "/helper/child" : nativePath;
    for (DDSpan span : allReportedSpans()) {
      if (!"spark.stage".contentEquals(span.getOperationName())) {
        assertEquals(expected, span.getTag("notebook_path"));
      }
    }
  }

  private static Stream<Arguments> notebookPaths() {
    return Arrays.stream(ParentMode.values())
        .flatMap(
            mode -> Stream.of(null, "", "/native/child").map(path -> Arguments.of(mode, path)));
  }

  @ParameterizedTest
  @MethodSource("resolvedJobSources")
  void injectedWorkflowJobTagUsesResolvedId(ParentMode mode, String source) throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    Properties props = withSql(resolvedWorkflowProps(source), 1L);
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 1L, 101_500);
    runJob(listener, 2, 102_000, 103_000, propsWithoutSql(props));
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(mode == ParentMode.LEGACY ? 2 : 3);
    for (DDSpan span : allReportedSpans()) {
      if (!"spark.stage".contentEquals(span.getOperationName())) {
        assertNotebookTags(span, "42", "77");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("resolvedJobSources")
  void resolvedRootNotebookMatchesFlagOff(ParentMode mode, String source) throws Exception {
    Properties props = resolvedWorkflowProps(source);
    props.setProperty(INJECTED_PREFIX + "root_job_id", "42");
    assertEquals(goldenSpans(mode, false, props, false), goldenSpans(mode, true, props, false));
  }

  private static Stream<Arguments> resolvedJobSources() {
    return Arrays.stream(ParentMode.values())
        .flatMap(mode -> Stream.of("group", "workload").map(source -> Arguments.of(mode, source)));
  }

  private static Properties resolvedWorkflowProps(String source) {
    Properties props = taskProps("42", JOB_RUN_ID, "1");
    props.remove("spark.databricks.job.id");
    props.setProperty(
        source.equals("group") ? "spark.jobGroup.id" : "spark.databricks.workload.id",
        source.equals("group") ? "scheduler_job-42-run-1-action-0" : "99-42-1");
    return props;
  }

  @ParameterizedTest
  @EnumSource(
      value = ParentMode.class,
      names = {"SPAN_LINKS", "EXPERIMENTAL"})
  void lateInjectedContextIsAdoptedOnce(ParentMode mode) throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    runJob(listener, 1, 100_000, 101_000, plainTaskProps("42", JOB_RUN_ID, "1"));
    Properties injected = withSql(taskProps("42", JOB_RUN_ID, "1"), 2L);
    injected.remove("spark.databricks.notebook.path");
    injected.setProperty("spark.datadog.tags.notebook_path", "/helper/late");
    String runUrl = "https://workspace.example.com/jobs/42/runs/1?o=99";
    injected.setProperty("spark.datadog.tags.databricks_run_url", runUrl);
    sqlStart(listener, 2L, 102_000);
    runJob(listener, 2, 102_000, 103_000, injected);
    sqlEnd(listener, 2L, 103_500);
    Properties conflicting = taskProps("42", JOB_RUN_ID, "1");
    conflicting.setProperty(INJECTED_PREFIX + "root_job_id", "444");
    conflicting.setProperty(INJECTED_PREFIX + "root_job_run_id", "555");
    conflicting.setProperty(INJECTED_PREFIX + "root_task_run_id", "666");
    runJob(listener, 3, 104_000, 105_000, conflicting);
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(4);

    List<DDSpan> all = allReportedSpans();
    DDSpan app = onlySpan(all, "spark.application");
    assertEquals(0L, app.getParentId());
    assertLink(app, new DatabricksParentContext("44", "55", "66", 0));
    assertEquals("databricks_notebook_run", app.getTag("_dd.spark.application_scope"));
    assertEquals("/helper/late", app.getTag("notebook_path"));
    assertEquals(runUrl, app.getTag("databricks_run_url"));
    assertEquals("77", app.getTag("databricks_notebook_run_id"));
    for (DDSpan job : spans(all, "spark.job")) {
      assertEquals(app.getTraceId(), job.getTraceId());
      if (((Number) job.getTag("job_id")).intValue() != 2) {
        assertEquals(app.getSpanId(), job.getParentId());
      }
      if (((Number) job.getTag("job_id")).intValue() == 3) {
        assertEquals("44", job.getTag("databricks_job_id"));
      }
    }
    DDSpan sql = onlySpan(all, "spark.sql");
    assertEquals(app.getTraceId(), sql.getTraceId());
    assertEquals(app.getSpanId(), sql.getParentId());
    assertEquals("44", sql.getTag("databricks_job_id"));
  }

  @ParameterizedTest
  @MethodSource("lateNotebookCases")
  void idleClosedNotebookWorkKeepsTaskCorrelation(ParentMode mode, String scenario, boolean sqlWork)
      throws Exception {
    boolean enabled = !scenario.equals("flag-off");
    boolean injected = scenario.equals("valid");
    configureParentMode(mode, enabled);
    Properties props =
        spy(
            scenario.equals("no-helper")
                ? plainTaskProps("42", JOB_RUN_ID, "1")
                : taskProps("42", JOB_RUN_ID, "1"));
    if (scenario.equals("invalid")) {
      props.setProperty(INJECTED_PREFIX + "root_task_run_id", "invalid");
    } else if (scenario.equals("root-notebook")) {
      props.setProperty(INJECTED_PREFIX + "root_job_id", "42");
    }
    String runUrl = "https://workspace.example.com/jobs/42/runs/1?o=99";
    props.setProperty("spark.datadog.tags.databricks_run_url", runUrl);
    props.setProperty("spark.datadog.tags.notebook_path", "/helper/late");
    TestListener listener = notebookListener();
    runJob(listener, 1, 100_000, 101_000, props);
    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));

    runNotebookWorkAfterClose(listener, props, sqlWork);
    writer.waitForTraces(3);
    List<DDSpan> all = allReportedSpans();
    List<DDSpan> jobs =
        spans(all, "spark.job").stream()
            .filter(span -> span.getStartTime() >= MILLISECONDS.toNanos(200_000))
            .collect(Collectors.toList());
    DDSpan top = sqlWork ? onlySpan(all, "spark.sql") : onlySpan(jobs, "spark.job");
    DatabricksParentContext expected =
        injected
            ? new DatabricksParentContext("44", "55", "66", 0)
            : new DatabricksParentContext("42", JOB_RUN_ID, "1", 0);
    assertEquals(expected.getTraceId(), top.getTraceId());
    assertEquals(expected.getSpanId(), top.getParentId());
    assertTrue(top.getLinks().isEmpty());
    List<DDSpan> lateSpans = new ArrayList<>(jobs);
    if (sqlWork) {
      lateSpans.add(top);
    }
    for (DDSpan span : lateSpans) {
      assertEquals(expected.getTraceId(), span.getTraceId());
      assertEquals(Boolean.TRUE, span.getTag("_dd.spark.late_to_task_run"));
      assertEquals(runUrl, span.getTag("databricks_run_url"));
      assertNull(span.getTag("databricks_root_run_url"));
      if (span != top) {
        assertEquals(top.getSpanId(), span.getParentId());
      }
      if (injected) {
        assertNotebookTags(span, "42", "77");
      } else {
        assertEquals("/helper/late", span.getTag("notebook_path"));
        assertNull(span.getTag("databricks_notebook_run_id"));
        assertEquals(span == top ? "42" : null, span.getTag("databricks_job_id"));
      }
    }
    if (!enabled) {
      verify(props, never()).getProperty(startsWith(INJECTED_PREFIX));
    }
    listener.finishApplication(300_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(), "spark.application").size());
  }

  private static Stream<Arguments> lateNotebookCases() {
    return Stream.of(ParentMode.SPAN_LINKS, ParentMode.EXPERIMENTAL)
        .flatMap(mode ->
            Stream.of("valid", "flag-off", "no-helper", "invalid", "root-notebook")
                .flatMap(scenario ->
                    Stream.of(false, true).map(sql -> Arguments.of(mode, scenario, sql))));
  }

  @ParameterizedTest
  @MethodSource("finishedNotebookCases")
  void notebookWorkAfterApplicationFinishKeepsNativeParent(
      ParentMode mode, boolean existingRun, boolean sqlWork) throws Exception {
    configureParentMode(mode, true);
    TestListener listener = notebookListener();
    Properties props = taskProps("42", JOB_RUN_ID, "1");
    if (existingRun) {
      runJob(listener, 1, 100_000, 101_000, props);
    }
    listener.finishApplication(102_000, null, 0, null);
    runNotebookWorkAfterClose(listener, props, sqlWork);
    writer.waitForTraces(existingRun ? 3 : 1);

    List<DDSpan> all = allReportedSpans();
    List<DDSpan> jobs =
        spans(all, "spark.job").stream()
            .filter(span -> span.getStartTime() >= MILLISECONDS.toNanos(200_000))
            .collect(Collectors.toList());
    DDSpan top = sqlWork ? onlySpan(all, "spark.sql") : onlySpan(jobs, "spark.job");
    DatabricksParentContext nativeParent = new DatabricksParentContext("42", JOB_RUN_ID, "1", 0);
    assertEquals(nativeParent.getTraceId(), top.getTraceId());
    assertEquals(nativeParent.getSpanId(), top.getParentId());
    assertEquals("42", top.getTag("databricks_job_id"));
    assertNull(top.getTag("databricks_notebook_run_id"));
    assertEquals(existingRun ? Boolean.TRUE : null, top.getTag("_dd.spark.late_to_task_run"));
    for (DDSpan job : jobs) {
      assertEquals(nativeParent.getTraceId(), job.getTraceId());
      assertEquals(existingRun ? Boolean.TRUE : null, job.getTag("_dd.spark.late_to_task_run"));
      assertNull(job.getTag("databricks_notebook_run_id"));
      if (sqlWork) {
        assertEquals(top.getSpanId(), job.getParentId());
        assertNull(job.getTag("databricks_job_id"));
      }
    }
    assertEquals(existingRun ? 1 : 0, spans(all, "spark.application").size());
  }

  private static Stream<Arguments> finishedNotebookCases() {
    return Stream.of(ParentMode.SPAN_LINKS, ParentMode.EXPERIMENTAL)
        .flatMap(mode ->
            Stream.of(false, true)
                .flatMap(existing ->
                    Stream.of(false, true).map(sql -> Arguments.of(mode, existing, sql))));
  }

  private void runNotebookWorkAfterClose(TestListener listener, Properties props, boolean sqlWork) {
    if (sqlWork) {
      withSql(props, 2L);
      sqlStart(listener, 2L, 200_000);
    }
    runJob(listener, 2, 200_000, 201_000, props);
    if (sqlWork) {
      runJob(listener, 3, 202_000, 203_000, props);
      sqlEnd(listener, 2L, 203_500);
    }
  }

  private List<List<Object>> unidentifiableNotebookSpans(
      ParentMode mode, boolean injected, Properties props) throws Exception {
    configureParentMode(mode, injected);
    injectSysConfig(ID_GENERATION_STRATEGY, "SEQUENTIAL");
    injectSysConfig(TRACE_128_BIT_TRACEID_GENERATION_ENABLED, "false");
    ListWriter ownWriter = new ListWriter();
    CoreTracer ownTracer = CoreTracer.builder().writer(ownWriter).strictTraceWrites(true).build();
    AgentTracer.TracerAPI shared = AgentTracer.get();
    AgentTracer.forceRegister(ownTracer);
    try {
      TestListener listener = notebookListener();
      sqlStart(listener, 1L, 100_000);
      runJob(listener, 1, 100_000, 101_000, withSql(propsWithoutSql(props), 1L));
      sqlEnd(listener, 1L, 101_500);
      runJob(listener, 2, 102_000, 103_000, propsWithoutSql(props));
      listener.finishApplication(200_000, null, 0, null);
      ownWriter.waitForTraces(2);
      return snapshotSpans(ownWriter);
    } finally {
      ownTracer.close();
      AgentTracer.forceRegister(shared);
    }
  }

  @ParameterizedTest
  @MethodSource("invalidRootIds")
  void invalidRootIdsKeepExistingSpans(ParentMode mode, String key, String value) throws Exception {
    Properties props = taskProps("42", JOB_RUN_ID, "1");
    if (value == null) {
      props.remove(INJECTED_PREFIX + key);
    } else {
      props.setProperty(INJECTED_PREFIX + key, value);
    }
    assertEquals(goldenSpans(mode, false, props, false), goldenSpans(mode, true, props, false));
  }

  private static Stream<Arguments> invalidRootIds() {
    return Arrays.stream(ParentMode.values())
        .flatMap(mode ->
            Stream.of("root_job_id", "root_job_run_id", "root_task_run_id")
                .flatMap(key ->
                    Stream.of(null, "", "-1", "1.5", " 1", "1 ", "1x", "١")
                        .map(value -> Arguments.of(mode, key, value))));
  }

  @ParameterizedTest
  @MethodSource("unchangedCases")
  void disabledMissingAndRootContextsMatchGoldenSpans(
      ParentMode mode, boolean jobCluster, String scenario) throws Exception {
    Properties plain = plainTaskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    Properties props =
        scenario.equals("no-helper") ? plain : taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    if (scenario.equals("root-notebook")) {
      props.setProperty(INJECTED_PREFIX + "root_job_id", JOB_ID);
    }
    assertEquals(
        goldenSpans(mode, false, plain, jobCluster),
        goldenSpans(mode, !scenario.equals("flag-off"), props, jobCluster));
  }

  private static Stream<Arguments> unchangedCases() {
    return Arrays.stream(ParentMode.values())
        .flatMap(mode ->
            Stream.of(false, true)
                .flatMap(cluster ->
                    Stream.of("flag-off", "no-helper", "root-notebook")
                        .map(scenario -> Arguments.of(mode, cluster, scenario))));
  }

  @ParameterizedTest
  @EnumSource(ParentMode.class)
  void disabledFlagNeverReadsInjectedPropertiesAndPreservesGenericTags(ParentMode mode)
      throws Exception {
    configureParentMode(mode, false);
    Properties props = spy(withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 1L));
    props.setProperty("spark.datadog.tags.notebook_path", "/generic/notebook");
    TestListener listener = notebookListener();
    sqlStart(listener, 1L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 1L, 101_500);
    listener.finishApplication(200_000, null, 0, null);
    writer.waitForTraces(mode == ParentMode.LEGACY ? 1 : 2);
    verify(props, never()).getProperty(startsWith(INJECTED_PREFIX));
    for (DDSpan span : allReportedSpans()) {
      assertEquals("/generic/notebook", span.getTag("notebook_path"));
      assertNull(span.getTag("databricks_run_url"));
      assertNull(span.getTag("databricks_notebook_run_id"));
    }
  }

  private enum ParentMode {
    LEGACY,
    SPAN_LINKS,
    EXPERIMENTAL
  }

  private static void configureParentMode(ParentMode mode, boolean injected) {
    injectSysConfig(
        DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, Boolean.toString(mode == ParentMode.SPAN_LINKS));
    injectSysConfig(
        DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED, Boolean.toString(mode == ParentMode.EXPERIMENTAL));
    injectSysConfig(DATA_JOBS_DATABRICKS_INJECTED_PARENT_ENABLED, Boolean.toString(injected));
  }

  private TestListener notebookListener() {
    SparkConf conf = new SparkConf(false).set("spark.databricks.sparkContextId", "ctx");
    return new TestListener(conf, clock.source);
  }

  private static Properties propsWithoutSql(Properties props) {
    Properties result = new Properties();
    result.putAll(props);
    result.remove(SQLExecution.EXECUTION_ID_KEY());
    return result;
  }

  private static void assertNotebookTags(DDSpan span, String workflowJob, String runId) {
    assertEquals("44", span.getTag("databricks_job_id"));
    assertEquals("55", span.getTag("databricks_job_run_id"));
    assertEquals("66", span.getTag("databricks_task_run_id"));
    assertEquals("/Shared/child", span.getTag("notebook_path"));
    assertEquals(workflowJob, span.getTag("databricks_notebook_workflow_job_id"));
    assertEquals(runId, span.getTag("databricks_notebook_run_id"));
    assertEquals("88", span.getTag("databricks_notebook_parent_run_id"));
  }

  private static List<List<Object>> snapshotLinks(DDSpan span) {
    List<List<Object>> links = new ArrayList<>();
    for (AgentSpanLink link : span.getLinks()) {
      links.add(
          Arrays.asList(
              link.traceId(),
              link.spanId(),
              link.traceFlags(),
              link.traceState(),
              link.attributes()));
    }
    return links;
  }

  /** Compares actual IDs, topology, links and complete tag maps with deterministic IDs. */
  private List<List<Object>> goldenSpans(
      ParentMode mode, boolean injected, Properties props, boolean jobCluster) throws Exception {
    configureParentMode(mode, injected);
    injectSysConfig(ID_GENERATION_STRATEGY, "SEQUENTIAL");
    injectSysConfig(TRACE_128_BIT_TRACEID_GENERATION_ENABLED, "false");
    ListWriter ownWriter = new ListWriter();
    CoreTracer ownTracer = CoreTracer.builder().writer(ownWriter).strictTraceWrites(true).build();
    AgentTracer.TracerAPI shared = AgentTracer.get();
    AgentTracer.forceRegister(ownTracer);
    try {
      SparkConf conf = new SparkConf(false).set("spark.databricks.sparkContextId", "ctx");
      if (jobCluster) {
        conf.set("spark.databricks.clusterUsageTags.clusterName", "job-1234-run-5678");
      }
      TestListener listener = new TestListener(conf, clock.source);
      listener.onApplicationStart(applicationStart("golden"));
      Properties sql = withSql(propsWithoutSql(props), 1L);
      sqlStart(listener, 1L, 100_000);
      runJob(listener, 1, 100_000, 101_000, sql);
      sqlEnd(listener, 1L, 101_500);
      // A shared driver hosts a second run; both are swept before a late job of the first.
      Properties sibling = propsWithoutSql(props);
      sibling.setProperty("spark.databricks.job.runId", "9013");
      runJob(listener, 2, 102_000, 103_000, sibling);
      listener.sweepIdleDatabricksTaskRuns(103_000 + TIMEOUT_MS);
      runJob(listener, 3, 200_000, 201_000, propsWithoutSql(props));
      listener.finishApplication(300_000, null, 0, null);
      ownWriter.waitForTraces(mode == ParentMode.LEGACY ? 3 : 5);
      return snapshotSpans(ownWriter);
    } finally {
      ownTracer.close();
      AgentTracer.forceRegister(shared);
    }
  }

  private static List<List<Object>> snapshotSpans(ListWriter spanWriter) {
    return spanWriter.stream()
        .flatMap(List::stream)
        .sorted(
            Comparator.comparingLong(DDSpan::getStartTime)
                .thenComparing(span -> span.getOperationName().toString()))
        .map(span ->
            Arrays.<Object>asList(
                span.getOperationName().toString(),
                span.getTraceId(),
                span.getSpanId(),
                span.getParentId(),
                span.getStartTime(),
                span.getDurationNano(),
                span.isError(),
                new HashMap<>(span.getTags()),
                snapshotLinks(span)))
        .collect(Collectors.toList());
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  /** Runs one single-stage job from {@code startMs} to {@code endMs}, keeping wall = event time. */
  private void runJob(
      TestListener listener, int jobId, long startMs, long endMs, Properties props) {
    int stageId = jobId * 10;
    at(startMs);
    listener.onJobStart(jobStart(jobId, startMs, props, stageId));
    listener.onStageSubmitted(stageSubmitted(stageId, startMs, props));
    at(endMs);
    listener.onStageCompleted(stageCompleted(stageId, endMs));
    listener.onJobEnd(jobSucceeded(jobId, endMs));
  }

  /**
   * Closes the run idle at {@code lastActivityMs + timeout}, waits for its {@code jobCount} job
   * chunks plus the application chunk, and returns the application span.
   */
  private DDSpan closeAndGetApplication(TestListener listener, long lastActivityMs, int jobCount)
      throws Exception {
    listener.sweepIdleDatabricksTaskRuns(lastActivityMs + TIMEOUT_MS);
    writer.waitForTraces(jobCount + 1);
    return onlySpan(allReportedSpans(), "spark.application");
  }

  private void sqlStart(TestListener listener, long executionId, long timeMs) {
    at(timeMs);
    listener.onOtherEvent(
        new SparkListenerSQLExecutionStart(executionId, "desc", "details", "plan", null, timeMs));
  }

  private void sqlEnd(TestListener listener, long executionId, long timeMs) {
    at(timeMs);
    listener.onOtherEvent(new SparkListenerSQLExecutionEnd(executionId, timeMs));
  }

  private void at(long wallMs) {
    clock.source.set(MILLISECONDS.toNanos(wallMs));
  }

  private static TestListener databricksListener(TestClock clock) {
    // `false`: do not load spark.* system properties
    SparkConf conf = new SparkConf(false).set("spark.databricks.sparkContextId", "ctx");
    return new TestListener(conf, clock.source);
  }

  /** The Spark 2.4 constructor: spark-common compiles its tests against Spark 2.4. */
  private static SparkListenerApplicationStart applicationStart(String appName) {
    return new SparkListenerApplicationStart(
        appName, Option.apply("app-id"), 50_000L, "some_user", Option.empty(), Option.empty());
  }

  private static final String[] SQL_EXECUTION_MAPS = {
    "sqlSpans", "sqlQueries", "sqlPlans", "sqlMetrics", "sqlToDatabricksTaskRun"
  };

  @SuppressWarnings("unchecked")
  private static Map<Long, ?> sqlExecutionMap(AbstractDatadogSparkListener listener, String name) {
    try {
      Field field = AbstractDatadogSparkListener.class.getDeclaredField(name);
      field.setAccessible(true);
      return (Map<Long, ?>) field.get(listener);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Could not read " + name, e);
    }
  }

  private static void markApplicationEnded(AbstractDatadogSparkListener listener) {
    try {
      Field applicationEnded =
          AbstractDatadogSparkListener.class.getDeclaredField("applicationEnded");
      applicationEnded.setAccessible(true);
      applicationEnded.setBoolean(listener, true);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Could not mark application as ended", e);
    }
  }

  private static DatabricksParentContext taskContext(String taskRunId) {
    return new DatabricksParentContext(JOB_ID, JOB_RUN_ID, taskRunId, 0);
  }

  private static DDSpan appForTaskRun(List<DDSpan> apps, String taskRunId) {
    return apps.stream()
        .filter(a -> taskRunId.equals(a.getTag("databricks_task_run_id")))
        .findFirst()
        .orElseThrow(AssertionError::new);
  }

  private static long metric(DDSpan span, String name) {
    Object value = span.getTag(name);
    assertTrue(value instanceof Number, name + " should be a metric, was " + value);
    return ((Number) value).longValue();
  }

  private List<DDSpan> allReportedSpans() {
    return writer.stream().flatMap(List::stream).collect(Collectors.toList());
  }

  private static List<DDSpan> spans(List<DDSpan> all, String operationName) {
    return all.stream()
        .filter(span -> operationName.contentEquals(span.getOperationName()))
        .collect(Collectors.toList());
  }

  private static DDSpan onlySpan(List<DDSpan> all, String operationName) {
    List<DDSpan> matching = spans(all, operationName);
    assertEquals(1, matching.size(), "expected exactly one " + operationName);
    return matching.get(0);
  }

  private static void assertLink(DDSpan span, DatabricksParentContext expected) {
    assertEquals(1, span.getLinks().size());
    AgentSpanLink link = span.getLinks().get(0);
    assertEquals(expected.getTraceId(), link.traceId());
    assertEquals(expected.getSpanId(), link.spanId());
  }

  /** Holds the test clock so no bootstrap type appears in this class's own signatures. */
  private static final class TestClock {
    final ControllableTimeSource source = new ControllableTimeSource();
  }

  // Event builders for Spark 2.4 / Scala 2.12 (the spark-common test classpath).

  private static Properties taskProps(String jobId, String jobRunId, String taskRunId) {
    Properties p = plainTaskProps(jobId, jobRunId, taskRunId);
    p.setProperty(INJECTED_PREFIX + "root_job_id", "44");
    p.setProperty(INJECTED_PREFIX + "root_job_run_id", "55");
    p.setProperty(INJECTED_PREFIX + "root_task_run_id", "66");
    p.setProperty(INJECTED_PREFIX + "run_id", "77");
    p.setProperty(INJECTED_PREFIX + "parent_run_id", "88");
    p.setProperty("spark.databricks.notebook.path", "/Shared/child");
    return p;
  }

  private static Properties plainTaskProps(String jobId, String jobRunId, String taskRunId) {
    Properties p = new Properties();
    p.setProperty("spark.databricks.job.id", jobId);
    p.setProperty("spark.databricks.job.parentRunId", jobRunId);
    p.setProperty("spark.databricks.job.runId", taskRunId);
    return p;
  }

  private static Properties withSql(Properties p, long executionId) {
    p.setProperty(SQLExecution.EXECUTION_ID_KEY(), Long.toString(executionId));
    return p;
  }

  private static StageInfo stageInfo(int stageId) {
    return new StageInfo(
        stageId,
        0,
        "stage",
        1,
        JavaConverters.asScalaBuffer(Collections.<RDDInfo>emptyList()),
        JavaConverters.asScalaBuffer(Collections.<Object>emptyList()),
        "details",
        null,
        null);
  }

  private static SparkListenerJobStart jobStart(
      int jobId, long timeMs, Properties props, int... stageIds) {
    List<StageInfo> infos = new ArrayList<>();
    for (int id : stageIds) {
      infos.add(stageInfo(id));
    }
    return new SparkListenerJobStart(jobId, timeMs, JavaConverters.asScalaBuffer(infos), props);
  }

  private static SparkListenerJobEnd jobSucceeded(int jobId, long timeMs) {
    return new SparkListenerJobEnd(jobId, timeMs, JobSucceeded$.MODULE$);
  }

  private static SparkListenerJobEnd jobFailed(int jobId, long timeMs, String message) {
    return new SparkListenerJobEnd(jobId, timeMs, new JobFailed(new RuntimeException(message)));
  }

  private static SparkListenerStageSubmitted stageSubmitted(
      int stageId, long timeMs, Properties props) {
    StageInfo s = stageInfo(stageId);
    s.submissionTime_$eq(Option.<Object>apply(timeMs));
    return new SparkListenerStageSubmitted(s, props);
  }

  private static SparkListenerStageCompleted stageCompleted(int stageId, long timeMs) {
    StageInfo s = stageInfo(stageId);
    s.completionTime_$eq(Option.<Object>apply(timeMs));
    return new SparkListenerStageCompleted(s);
  }

  private static SparkListenerTaskEnd taskEnd(
      int stageId, long launchMs, long finishMs, long runTimeMs) {
    TaskInfo info =
        new TaskInfo(0L, 0, 0, launchMs, "exec-1", "host", TaskLocality.PROCESS_LOCAL(), false);
    info.markFinished(TaskState.FINISHED(), finishMs);
    TaskMetrics metrics = new TaskMetrics();
    metrics.setExecutorRunTime(runTimeMs);
    return new SparkListenerTaskEnd(stageId, 0, "ResultTask", Success$.MODULE$, info, metrics);
  }

  private static SparkListenerExecutorAdded executorAdded(long timeMs, String id, int cores) {
    return new SparkListenerExecutorAdded(
        timeMs,
        id,
        new ExecutorInfo("host", cores, new scala.collection.immutable.HashMap<String, String>()));
  }

  private static SparkListenerExecutorMetricsUpdate heartbeat() {
    return new SparkListenerExecutorMetricsUpdate(
        "driver",
        JavaConverters.asScalaBuffer(
            Collections.<Tuple4<Object, Object, Object, Seq<AccumulableInfo>>>emptyList()));
  }

  /** Concrete Scala 2.12 listener with real stage handling and an injected clock. */
  private static final class TestListener extends AbstractDatadogSparkListener {
    TestListener(SparkConf conf, TimeSource clock) {
      super(conf, "app-id", "2.4.0", clock);
    }

    @Override
    protected String getSparkJobName(SparkListenerJobStart jobStart) {
      return "job";
    }

    @Override
    protected ArrayList<Integer> getSparkJobStageIds(SparkListenerJobStart jobStart) {
      ArrayList<Integer> ids = new ArrayList<>();
      for (StageInfo s : JavaConverters.seqAsJavaList(jobStart.stageInfos())) {
        ids.add(s.stageId());
      }
      return ids;
    }

    @Override
    protected int getStageCount(SparkListenerJobStart jobStart) {
      return jobStart.stageInfos().length();
    }

    @Override
    protected Collection<SparkPlanInfo> getPlanInfoChildren(SparkPlanInfo info) {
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

  /** Keeps what was written before {@link #close()}, which clears a {@link ListWriter}. */
  private static final class SpansWrittenBeforeClose extends ListWriter {
    final List<DDSpan> writtenBeforeClose = new ArrayList<>();

    @Override
    public void close() {
      for (List<DDSpan> trace : this) {
        writtenBeforeClose.addAll(trace);
      }
      super.close();
    }
  }
}
