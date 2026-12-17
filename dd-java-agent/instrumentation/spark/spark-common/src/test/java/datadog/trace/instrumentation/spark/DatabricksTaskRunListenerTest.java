package datadog.trace.instrumentation.spark;

import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_EXPERIMENTAL_FEATURES_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS_ENABLED;
import static datadog.trace.instrumentation.spark.SparkTestEvents.applicationStart;
import static datadog.trace.instrumentation.spark.SparkTestEvents.executorAdded;
import static datadog.trace.instrumentation.spark.SparkTestEvents.jobFailed;
import static datadog.trace.instrumentation.spark.SparkTestEvents.jobStart;
import static datadog.trace.instrumentation.spark.SparkTestEvents.jobSucceeded;
import static datadog.trace.instrumentation.spark.SparkTestEvents.stageCompleted;
import static datadog.trace.instrumentation.spark.SparkTestEvents.stageSubmitted;
import static datadog.trace.instrumentation.spark.SparkTestEvents.taskEnd;
import static datadog.trace.instrumentation.spark.SparkTestEvents.withSql;
import static datadog.trace.instrumentation.spark.SparkTestSpans.allReportedSpans;
import static datadog.trace.instrumentation.spark.SparkTestSpans.metric;
import static datadog.trace.instrumentation.spark.SparkTestSpans.onlySpan;
import static datadog.trace.instrumentation.spark.SparkTestSpans.spans;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTags;
import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanLink;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.spark.SparkConf;
import org.apache.spark.scheduler.AccumulableInfo;
import org.apache.spark.scheduler.SparkListenerExecutorMetricsUpdate;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionEnd;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionStart;
import org.apache.spark.sql.streaming.SinkProgress;
import org.apache.spark.sql.streaming.SourceProgress;
import org.apache.spark.sql.streaming.StateOperatorProgress;
import org.apache.spark.sql.streaming.StreamingQueryListener;
import org.apache.spark.sql.streaming.StreamingQueryProgress;
import org.junit.jupiter.api.Test;
import scala.Tuple4;
import scala.collection.JavaConverters;
import scala.collection.Seq;

/** Per-Databricks-task-run {@code spark.application} spans, driven by synthetic Spark events. */
@WithConfig(key = DATA_JOBS_ENABLED, value = "true")
@WithConfig(key = DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, value = "true")
@WithConfig(key = DATA_JOBS_SPARK_DATABRICKS_TASK_IDLE_TIMEOUT_SECONDS, value = "30")
class DatabricksTaskRunListenerTest extends AbstractInstrumentationTest {
  private static final String JOB_ID = "1234";
  private static final String JOB_RUN_ID = "5678";
  private static final String TASK_RUN_ID = "9012";
  private static final long TIMEOUT_MS = 30_000L;

  private final TestClock clock = new TestClock();

  // ---------------------------------------------------------------------------------------------
  // Case 1: shape and link
  // ---------------------------------------------------------------------------------------------

  @Test
  void taskRunApplicationIsLinkedRootOfSqlAndJobSpans() throws Exception {
    TestSparkListener listener = databricksListener(clock);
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

    List<DDSpan> all = allReportedSpans(writer);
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
    TestSparkListener listener = new TestSparkListener(conf, clock.source);
    listener.onApplicationStart(applicationStart("databricks-app"));
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "1"));
    runJob(listener, 2, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "2"));

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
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
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "1"));
    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);

    listener.onApplicationStart(applicationStart("late-start"));
    runJob(listener, 2, 200_000, 201_000, taskProps(JOB_ID, JOB_RUN_ID, "2"));
    listener.sweepIdleDatabricksTaskRuns(201_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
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
    TestSparkListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 7L);

    // The SQL execution starts before its first job, so it is the first activity.
    sqlStart(listener, 7L, 99_000);
    runJob(listener, 1, 100_000, 101_000, props);
    sqlEnd(listener, 7L, 102_000);

    writer.waitForTraces(1);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());
    assertFalse(spans(allReportedSpans(writer), "spark.job").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(102_000 + TIMEOUT_MS);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals(MILLISECONDS.toNanos(99_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(102_000 - 99_000), app.getDurationNano());

    listener.finishApplication(200_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 3: idle boundary, heartbeat throttle
  // ---------------------------------------------------------------------------------------------

  @Test
  void closesExactlyAtIdleTimeout() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS - 1);
    assertEquals(1, writer.size());
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(200_000, null, 0, null);
  }

  @Test
  void heartbeatsSweepAtMostOncePerThrottleInterval() throws Exception {
    TestSparkListener listener = databricksListener(clock);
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
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    // 7.5s after the last sweep: sweeps and closes.
    at(132_500);
    listener.onExecutorMetricsUpdate(heartbeat());
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(200_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Case 4: busy run (open SQL execution)
  // ---------------------------------------------------------------------------------------------

  @Test
  void openSqlExecutionKeepsRunOpen() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 3L);
    sqlStart(listener, 3L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 2 * TIMEOUT_MS);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    sqlEnd(listener, 3L, 162_000);
    writer.waitForTraces(1);
    listener.sweepIdleDatabricksTaskRuns(162_000 + TIMEOUT_MS - 1);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(162_000 + TIMEOUT_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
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
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);
    // No job yet maps this execution to a run.
    sqlStart(listener, 9L, 101_000);

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS - 1);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("idle", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(400_000, null, 0, null);
  }

  @Test
  void runningStreamingSqlExecutionDoesNotHoldTheRun() throws Exception {
    TestSparkListener listener = databricksListener(clock);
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
    TestSparkListener listener = databricksListener(clock);
    Properties props = taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID);
    runJob(listener, 1, 100_000, 101_000, props);
    listener.sweepIdleDatabricksTaskRuns(101_000 + TIMEOUT_MS);
    writer.waitForTraces(2);

    runJob(listener, 2, 200_000, 201_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(3);

    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan late =
        spans(allReportedSpans(writer), "spark.job").stream()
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

    DDSpan sql = onlySpan(allReportedSpans(writer), "spark.sql");
    DDSpan sqlJob =
        spans(allReportedSpans(writer), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(202_000))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(task.getTraceId(), sql.getTraceId());
    assertEquals(task.getSpanId(), sql.getParentId());
    assertEquals(Boolean.TRUE, sql.getTag("_dd.spark.late_to_task_run"));
    assertEquals(sql.getSpanId(), sqlJob.getParentId());
    assertEquals(Boolean.TRUE, sqlJob.getTag("_dd.spark.late_to_task_run"));

    listener.finishApplication(300_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(writer), "spark.application").size());
  }

  // ---------------------------------------------------------------------------------------------
  // Case 7: two task runs
  // ---------------------------------------------------------------------------------------------

  @Test
  void eachTaskRunGetsItsOwnLinkedApplication() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "9012"));
    runJob(listener, 2, 102_000, 103_000, taskProps(JOB_ID, JOB_RUN_ID, "9013"));
    listener.sweepIdleDatabricksTaskRuns(103_000 + TIMEOUT_MS);
    writer.waitForTraces(4);

    List<DDSpan> all = allReportedSpans(writer);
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
    TestSparkListener listener = databricksListener(clock);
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
    TestSparkListener listener = databricksListener(clock);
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
    TestSparkListener listener = databricksListener(clock);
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
    TestSparkListener listener = databricksListener(clock);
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
    assertEquals(1, spans(allReportedSpans(writer), "spark.application").size());
    assertEquals(2L, metric(app, "spark.max_executor_count"));
  }

  @Test
  void taskMetricsReachTheRunApplication() throws Exception {
    TestSparkListener listener = databricksListener(clock);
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
    TestSparkListener listener = databricksListener(clock);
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

    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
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
    TestSparkListener listener = databricksListener(clock);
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

    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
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
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    listener.finishApplication(105_000, null, 0, null);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("shutdown", app.getTag("_dd.spark.run_close_reason"));
    assertEquals("databricks_task_run", app.getTag("_dd.spark.application_scope"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());
  }

  @Test
  void jobAfterFinishApplicationKeepsLegacyParent() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    listener.finishApplication(100_000, null, 0, null);

    runJob(listener, 1, 101_000, 102_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    List<DDSpan> all = allReportedSpans(writer);
    assertTrue(spans(all, "spark.application").isEmpty());
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan job = onlySpan(all, "spark.job");
    assertEquals(task.getTraceId(), job.getTraceId());
    assertEquals(task.getSpanId(), job.getParentId());
    assertNull(job.getTag("_dd.spark.late_to_task_run"));
  }

  @Test
  void jobOfARunClosedAtShutdownIsTaggedLate() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);
    listener.finishApplication(102_000, null, 0, null);
    writer.waitForTraces(2);

    runJob(listener, 2, 103_000, 104_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(3);

    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan late =
        spans(allReportedSpans(writer), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(103_000))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(task.getTraceId(), late.getTraceId());
    assertEquals(task.getSpanId(), late.getParentId());
    assertEquals(Boolean.TRUE, late.getTag("_dd.spark.late_to_task_run"));
    assertEquals(1, spans(allReportedSpans(writer), "spark.application").size());
  }

  @Test
  void tracerShutdownClosesOpenRunsBeforeTheWriterCloses() throws Exception {
    SpansWrittenBeforeClose ownWriter = new SpansWrittenBeforeClose();
    CoreTracer ownTracer = CoreTracer.builder().writer(ownWriter).strictTraceWrites(true).build();
    AgentTracer.TracerAPI sharedTracer = AgentTracer.get();
    TestSparkListener listener;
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
    TestSparkListener listener = databricksListener(clock);
    at(100_000);
    listener.onJobStart(jobStart(1, 100_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID)));

    long staleAfter = Math.max(4 * TIMEOUT_MS, 3_600_000L);
    listener.sweepIdleDatabricksTaskRuns(100_000 + staleAfter - 1);
    assertEquals(0, writer.size());

    listener.sweepIdleDatabricksTaskRuns(100_000 + staleAfter);
    writer.waitForTraces(1);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(100_000), app.getStartTime());
    assertEquals(1, app.getDurationNano());

    listener.finishApplication(100_000 + staleAfter + 1, null, 0, null);
    assertEquals(1, spans(allReportedSpans(writer), "spark.application").size());
  }

  @Test
  void lateJobInAnOpenSqlExecutionOfAStaleRunKeepsItsSqlParentAndIsTaggedLate() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    Properties props = withSql(taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID), 4L);
    sqlStart(listener, 4L, 100_000);
    runJob(listener, 1, 100_000, 101_000, props);

    // The open SQL execution keeps the run busy, so it can only close as stale
    long staleAfter = Math.max(4 * TIMEOUT_MS, 3_600_000L);
    listener.sweepIdleDatabricksTaskRuns(101_000 + staleAfter);
    writer.waitForTraces(1);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));

    long lateStart = 101_000 + staleAfter + 1_000;
    runJob(listener, 2, lateStart, lateStart + 1_000, props);
    sqlEnd(listener, 4L, lateStart + 2_000);
    writer.waitForTraces(2);

    DDSpan sql = onlySpan(allReportedSpans(writer), "spark.sql");
    DDSpan late =
        spans(allReportedSpans(writer), "spark.job").stream()
            .filter(j -> j.getStartTime() == MILLISECONDS.toNanos(lateStart))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(app.getTraceId(), sql.getTraceId());
    assertEquals(sql.getTraceId(), late.getTraceId());
    assertEquals(sql.getSpanId(), late.getParentId());
    assertEquals(Boolean.TRUE, late.getTag("_dd.spark.late_to_task_run"));

    listener.finishApplication(lateStart + 3_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(writer), "spark.application").size());
  }

  // ---------------------------------------------------------------------------------------------
  // Case 12: eviction at the run cap
  // ---------------------------------------------------------------------------------------------

  @Test
  void oldestRunIsEvictedAndFinishedWhenTheCapIsReached() throws Exception {
    TestSparkListener listener = databricksListener(clock);
    at(100_000);
    // Jobs are left open so no job chunk is written; only the evicted run's span reaches the
    // writer.
    for (int i = 0; i <= 5000; i++) {
      listener.onJobStart(jobStart(i, 100_000 + i, taskProps(JOB_ID, JOB_RUN_ID, "task-" + i)));
    }
    writer.waitForTraces(1);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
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
    TestSparkListener listener = databricksListener(clock);
    at(100_000);
    // Jobs are left open so jobSpans exceeds its cap of 5000.
    for (int i = 0; i <= 5000; i++) {
      listener.onJobStart(jobStart(i, 100_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID)));
    }
    listener.onJobStart(jobStart(5001, 101_000, taskProps(JOB_ID, JOB_RUN_ID, "over-cap")));

    listener.finishApplication(105_000, null, 0, null);
    writer.waitForTraces(1);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals(TASK_RUN_ID, app.getTag("databricks_task_run_id"));
  }

  @Test
  void sqlExecutionsWithLostEndsAreBoundedOldestFirst() throws Exception {
    TestSparkListener listener = databricksListener(clock);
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
    TestSparkListener listener = databricksListener(clock);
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

    List<DDSpan> all = allReportedSpans(writer);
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
    TestSparkListener listener = databricksListener(clock);
    Properties props = new Properties();
    props.setProperty("spark.databricks.job.parentRunId", JOB_RUN_ID);
    runJob(listener, 1, 100_000, 101_000, props);
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 4 * TIMEOUT_MS);
    listener.finishApplication(300_000, null, 0, null);

    List<DDSpan> all = allReportedSpans(writer);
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
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));
    writer.waitForTraces(1);

    listener.sweepIdleDatabricksTaskRuns(101_000 + 4 * TIMEOUT_MS);
    listener.finishApplication(300_000, null, 0, null);

    List<DDSpan> all = allReportedSpans(writer);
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
    TestSparkListener listener = databricksListener(clock);
    runJob(listener, 1, 100_000, 101_000, taskProps(JOB_ID, JOB_RUN_ID, TASK_RUN_ID));

    DDSpan app = closeAndGetApplication(listener, 101_000, 1);
    DatabricksParentContext task = taskContext(TASK_RUN_ID);
    DDSpan job = onlySpan(allReportedSpans(writer), "spark.job");
    assertEquals(0, app.getParentId());
    assertLink(app, task);
    assertEquals(app.getSpanId(), job.getParentId());
    assertEquals(app.getTraceId(), job.getTraceId());

    listener.finishApplication(300_000, null, 0, null);
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  /** Runs one single-stage job from {@code startMs} to {@code endMs}, keeping wall = event time. */
  private void runJob(
      TestSparkListener listener, int jobId, long startMs, long endMs, Properties props) {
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
  private DDSpan closeAndGetApplication(
      TestSparkListener listener, long lastActivityMs, int jobCount) throws Exception {
    listener.sweepIdleDatabricksTaskRuns(lastActivityMs + TIMEOUT_MS);
    writer.waitForTraces(jobCount + 1);
    return onlySpan(allReportedSpans(writer), "spark.application");
  }

  private void sqlStart(TestSparkListener listener, long executionId, long timeMs) {
    at(timeMs);
    listener.onOtherEvent(
        new SparkListenerSQLExecutionStart(executionId, "desc", "details", "plan", null, timeMs));
  }

  private void sqlEnd(TestSparkListener listener, long executionId, long timeMs) {
    at(timeMs);
    listener.onOtherEvent(new SparkListenerSQLExecutionEnd(executionId, timeMs));
  }

  private void at(long wallMs) {
    clock.source.set(MILLISECONDS.toNanos(wallMs));
  }

  private static TestSparkListener databricksListener(TestClock clock) {
    // `false`: do not load spark.* system properties
    SparkConf conf = new SparkConf(false).set("spark.databricks.sparkContextId", "ctx");
    return new TestSparkListener(conf, clock.source);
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
    Properties p = new Properties();
    p.setProperty("spark.databricks.job.id", jobId);
    p.setProperty("spark.databricks.job.parentRunId", jobRunId);
    p.setProperty("spark.databricks.job.runId", taskRunId);
    return p;
  }

  private static SparkListenerExecutorMetricsUpdate heartbeat() {
    return new SparkListenerExecutorMetricsUpdate(
        "driver",
        JavaConverters.asScalaBuffer(
            Collections.<Tuple4<Object, Object, Object, Seq<AccumulableInfo>>>emptyList()));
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
