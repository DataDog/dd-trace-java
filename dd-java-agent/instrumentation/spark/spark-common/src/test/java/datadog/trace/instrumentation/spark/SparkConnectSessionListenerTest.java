package datadog.trace.instrumentation.spark;

import static datadog.trace.api.DDTags.ERROR_MSG;
import static datadog.trace.api.DDTags.ERROR_TYPE;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TAGS;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_PARENT_JOB_NAME;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_PARENT_JOB_NAMESPACE;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_PARENT_RUN_ID;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_ROOT_PARENT_JOB_NAME;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_ROOT_PARENT_JOB_NAMESPACE;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_ROOT_PARENT_RUN_ID;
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
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.spark.SparkConf;
import org.apache.spark.scheduler.SparkListenerExecutorRemoved;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationFailed;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationFinished;
import org.apache.spark.sql.connect.service.SparkListenerConnectSessionClosed;
import org.apache.spark.sql.connect.service.SparkListenerConnectSessionStarted;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionEnd;
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionStart;
import org.junit.jupiter.api.Test;

/** Per-session {@code spark.application} spans on a Spark Connect server. */
@WithConfig(key = DATA_JOBS_ENABLED, value = "true")
@WithConfig(key = TAGS, value = "team:djm,env:test")
class SparkConnectSessionListenerTest extends AbstractInstrumentationTest {
  private static final String SESSION_A = "8d3c1c2e-2f3e-4b8a-9c61-0e6d1f5a7b01";
  private static final String SESSION_B = "0b6f7a52-5d0c-4f8e-a1d3-6c2e9b4f8a02";
  private static final String SESSION_IDLE = "f1e2d3c4-b5a6-4978-8a9b-0c1d2e3f4a03";
  private static final String OL_PARENT_RUN_ID = "ad3b6baa-8d88-3b38-8dbe-f06232249a84";
  private static final String OL_ROOT_PARENT_JOB_NAME = "dag-push-to-s3-spark";
  private static final long MINUTE_MS = 60_000L;
  private static final long HOUR_MS = 60 * MINUTE_MS;
  private static final long DAY_MS = 24 * HOUR_MS;

  @Test
  void sessionApplicationRunsFromSessionStartToCloseWithItsSpansNested() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));

    Properties props = withSql(sessionJobProps("alice", SESSION_A), 1L);
    listener.onOtherEvent(
        new SparkListenerSQLExecutionStart(1L, "desc", "details", "plan", null, 2_900));
    listener.onJobStart(jobStart(1, 3_000, props, 10));
    listener.onStageSubmitted(stageSubmitted(10, 3_100, props));
    listener.onStageCompleted(stageCompleted(10, 3_900));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.onOtherEvent(new SparkListenerSQLExecutionEnd(1L, 4_100));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    writer.waitForTraces(2);

    List<DDSpan> all = allReportedSpans(writer);
    DDSpan app = onlySpan(all, "spark.application");
    DDSpan sql = onlySpan(all, "spark.sql");
    DDSpan job = onlySpan(all, "spark.job");
    assertEquals(0, app.getParentId());
    assertEquals(app.getTraceId(), sql.getTraceId());
    assertEquals(app.getSpanId(), sql.getParentId());
    assertEquals(app.getTraceId(), job.getTraceId());
    assertEquals(sql.getSpanId(), job.getParentId());
    assertEquals(MILLISECONDS.toNanos(2_000), app.getStartTime());
    assertEquals(MILLISECONDS.toNanos(3_000), app.getDurationNano());
    assertEquals(SESSION_A, app.getTag("spark_connect.session_id"));
    assertEquals("alice", app.getTag("spark_user"));
    assertEquals("connect-server", app.getTag("application_name"));
    assertEquals("env:test,team:djm", app.getTag("djm.tags"));
    assertEquals("spark_connect_session", app.getTag("_dd.spark.application_scope"));
    assertEquals("session_closed", app.getTag("_dd.spark.run_close_reason"));

    // The session's span is not emitted again, and no server-wide application span is added.
    listener.finishApplication(9_000, null, 0, null);
    assertEquals(1, spans(allReportedSpans(writer), "spark.application").size());
  }

  @Test
  void eachSessionHasItsOwnTraceWithTheTagsAllItsJobsShare() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_B, "bob", 2_100));
    // A session that never runs a job emits nothing.
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_IDLE, "carol", 2_200));

    // Session A sets model_name for the whole session and query_id per query.
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A, "q1")));
    listener.onJobStart(jobStart(2, 3_100, sessionJobProps("bob", SESSION_B)));
    listener.onJobEnd(jobSucceeded(1, 3_500));
    listener.onJobStart(jobStart(3, 3_600, sessionJobProps("alice", SESSION_A, "q2")));
    listener.onJobEnd(jobSucceeded(3, 4_000));
    listener.onJobEnd(jobFailed(2, 4_100, "some failure"));

    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_B, "bob", 6_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_IDLE, "carol", 6_500));
    listener.finishApplication(9_000, null, 0, null);
    writer.waitForTraces(5);

    List<DDSpan> all = allReportedSpans(writer);
    List<DDSpan> apps = spans(all, "spark.application");
    assertEquals(2, apps.size());
    DDSpan appA = appForSession(apps, SESSION_A);
    DDSpan appB = appForSession(apps, SESSION_B);
    assertNotEquals(appA.getTraceId(), appB.getTraceId());

    assertFalse(appA.isError());
    assertEquals("alice", appA.getTag("spark_user"));
    assertEquals("model_a", appA.getTag("model_name"));
    assertNull(appA.getTag("query_id"));

    assertTrue(appB.isError());
    assertEquals("bob", appB.getTag("spark_user"));
    assertEquals("Spark Application Failed", appB.getTag(ERROR_TYPE));
    assertEquals(MILLISECONDS.toNanos(3_900), appB.getDurationNano());

    for (DDSpan job : spans(all, "spark.job")) {
      DDSpan expectedApp = job.getTraceId().equals(appA.getTraceId()) ? appA : appB;
      assertEquals(expectedApp.getSpanId(), job.getParentId());
    }
    assertEquals("q1", jobSpan(all, 1).getTag("query_id"));
    assertEquals("q2", jobSpan(all, 3).getTag("query_id"));
  }

  @Test
  void sessionsStillOpenEndWithTheApplication() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.finishApplication(9_000, null, 0, null);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals(MILLISECONDS.toNanos(7_000), app.getDurationNano());
    assertEquals("shutdown", app.getTag("_dd.spark.run_close_reason"));
  }

  @Test
  void aDriverExceptionFailsTheSessionsItEnds() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.finishApplication(9_000, new OutOfMemoryError("driver out of memory"), 0, null);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertTrue(app.isError());
    assertEquals("driver out of memory", app.getTag(ERROR_MSG));
  }

  @Test
  void aDriverExitCodeFailsTheSessionsItEnds() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.finishApplication(9_000, null, 137, "killed");
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertTrue(app.isError());
    assertEquals("Spark Application Failed with exit code 137", app.getTag(ERROR_TYPE));
  }

  @Test
  void aSessionSeenOnlyThroughItsJobsStartsAtItsFirstJob() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals(MILLISECONDS.toNanos(3_000), app.getStartTime());
    assertEquals(SESSION_A, app.getTag("spark_connect.session_id"));
    // Without the session start, the user falls back to the server's.
    assertEquals("some_user", app.getTag("spark_user"));

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void jobsOutsideAnySessionKeepTheServerWideApplication() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    listener.onJobStart(jobStart(2, 6_000, new Properties()));
    listener.onJobEnd(jobSucceeded(2, 7_000));
    listener.finishApplication(9_000, null, 0, null);
    writer.waitForTraces(3);

    List<DDSpan> all = allReportedSpans(writer);
    List<DDSpan> apps = spans(all, "spark.application");
    assertEquals(2, apps.size());
    DDSpan session = appForSession(apps, SESSION_A);
    DDSpan server =
        apps.stream().filter(a -> a != session).findFirst().orElseThrow(AssertionError::new);
    assertNull(server.getTag("spark_connect.session_id"));
    assertNull(server.getTag("_dd.spark.application_scope"));
    assertEquals(session.getSpanId(), jobSpan(all, 1).getParentId());
    assertEquals(server.getSpanId(), jobSpan(all, 2).getParentId());
  }

  @Test
  void aFailedOperationMarksItsSessionUntilAJobSucceeds() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_B, "bob", 2_000));

    // A: a job succeeds, then a query fails analysis without running a job.
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 3_500));
    listener.onOtherEvent(
        new SparkListenerConnectOperationFailed(
            operationTag("alice", SESSION_A), 3_600, "[TABLE_OR_VIEW_NOT_FOUND] missing"));
    // B: a query fails analysis, then a later job succeeds.
    listener.onJobStart(jobStart(2, 3_000, sessionJobProps("bob", SESSION_B)));
    listener.onJobEnd(jobSucceeded(2, 3_500));
    listener.onOtherEvent(
        new SparkListenerConnectOperationFailed(operationTag("bob", SESSION_B), 3_600, "oops"));
    listener.onJobStart(jobStart(3, 3_700, sessionJobProps("bob", SESSION_B)));
    listener.onJobEnd(jobSucceeded(3, 3_800));

    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_B, "bob", 5_000));
    writer.waitForTraces(5);

    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
    DDSpan appA = appForSession(apps, SESSION_A);
    assertTrue(appA.isError());
    assertEquals("Spark SQL Failed", appA.getTag(ERROR_TYPE));
    assertEquals("[TABLE_OR_VIEW_NOT_FOUND] missing", appA.getTag(ERROR_MSG));
    assertFalse(appForSession(apps, SESSION_B).isError());

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void sessionApplicationReportsItsOwnTaskMetricsAndExecutors() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onExecutorAdded(executorAdded(1_000, "1", 4));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    Properties props = sessionJobProps("alice", SESSION_A);
    listener.onJobStart(jobStart(1, 3_000, props, 10));
    listener.onExecutorAdded(executorAdded(3_050, "2", 4));
    listener.onStageSubmitted(stageSubmitted(10, 3_100, props));
    listener.onTaskEnd(taskEnd(10, 3_200, 3_800, 1_234));
    listener.onStageCompleted(stageCompleted(10, 3_900));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals(2L, metric(app, "spark.max_executor_count"));
    assertEquals(1_234L, metric(app, "spark.executor_run_time"));
    assertEquals(1L, metric(app, "spark.task_completed_count"));

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void sessionMaxExecutorCountIncludesExecutorsLiveAtSessionStart() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onExecutorAdded(executorAdded(1_000, "1", 4));
    listener.onExecutorAdded(executorAdded(1_000, "2", 4));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onExecutorRemoved(new SparkListenerExecutorRemoved(2_500, "2", "idle"));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals(2L, metric(app, "spark.max_executor_count"));

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void sessionAnalysisFailureDoesNotFailTheServerApplication() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    // A job outside any session creates the server-wide application span.
    listener.onJobStart(jobStart(1, 2_500, new Properties()));
    listener.onJobEnd(jobSucceeded(1, 2_600));
    // A session query fails analysis, then the session recovers.
    listener.onSqlFailure(new RuntimeException("[TABLE_OR_VIEW_NOT_FOUND] missing"));
    listener.onOtherEvent(
        new SparkListenerConnectOperationFailed(
            operationTag("alice", SESSION_A), 3_000, "[TABLE_OR_VIEW_NOT_FOUND] missing"));
    listener.onJobStart(jobStart(2, 3_100, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(2, 3_200));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    listener.finishApplication(9_000, null, 0, null);
    writer.waitForTraces(3);

    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
    assertEquals(2, apps.size());
    DDSpan session = appForSession(apps, SESSION_A);
    DDSpan server =
        apps.stream().filter(a -> a != session).findFirst().orElseThrow(AssertionError::new);
    assertFalse(session.isError());
    assertFalse(server.isError());
  }

  @Test
  void anAnalysisFailureBeforeTheFirstConnectEventDoesNotFailTheServerApplication()
      throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onJobStart(jobStart(1, 2_500, new Properties()));
    listener.onJobEnd(jobSucceeded(1, 2_600));
    // The query thread reports the failure before the bus delivers the session's start event.
    listener.onSqlFailure(new RuntimeException("[TABLE_OR_VIEW_NOT_FOUND] missing"));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_700));
    listener.onOtherEvent(
        new SparkListenerConnectOperationFailed(
            operationTag("alice", SESSION_A), 2_800, "[TABLE_OR_VIEW_NOT_FOUND] missing"));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    listener.finishApplication(9_000, null, 0, null);
    // The server's own job is in its trace, and the session ran no job.
    writer.waitForTraces(1);

    DDSpan server = onlySpan(allReportedSpans(writer), "spark.application");
    assertNull(server.getTag("spark_connect.session_id"));
    assertFalse(server.isError());
  }

  @Test
  void aSessionJobAfterTheApplicationEndsDoesNotOpenASession() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onApplicationStart(applicationStart("connect-server"));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.finishApplication(3_000, null, 0, null);
    // Still queued on the listener bus when the application finished
    listener.onJobStart(jobStart(1, 3_100, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 3_200));
    writer.waitForTraces(2);

    List<DDSpan> all = allReportedSpans(writer);
    DDSpan server = onlySpan(all, "spark.application");
    assertNull(server.getTag("spark_connect.session_id"));
    assertEquals(server.getSpanId(), jobSpan(all, 1).getParentId());
  }

  @Test
  void aSessionWhoseCloseEventIsLostIsSweptAfterADay() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    writer.waitForTraces(1);

    // Twice Spark's default one-hour session timeout is not enough
    listener.sweepStaleConnectSessions(4_000 + DAY_MS - 1);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    listener.sweepStaleConnectSessions(4_000 + DAY_MS);
    writer.waitForTraces(2);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));
    // It ends at its last activity, not at the sweep.
    assertEquals(MILLISECONDS.toNanos(2_000), app.getDurationNano());

    // A later job of the swept session starts a new session span.
    long laterMs = 4_000 + 2 * DAY_MS;
    listener.onJobStart(jobStart(2, laterMs, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(2, laterMs + 1_000));
    listener.onOtherEvent(
        new SparkListenerConnectSessionClosed(SESSION_A, "alice", laterMs + 2_000));
    writer.waitForTraces(4);
    List<DDSpan> apps = spans(allReportedSpans(writer), "spark.application");
    assertEquals(2, apps.size());
    assertNotEquals(apps.get(0).getTraceId(), apps.get(1).getTraceId());

    listener.finishApplication(laterMs + 3_000, null, 0, null);
  }

  @Test
  void aSessionWithARunningStageIsNotSwept() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    Properties props = sessionJobProps("alice", SESSION_A);
    listener.onJobStart(jobStart(1, 3_000, props, 10));
    listener.onStageSubmitted(stageSubmitted(10, 3_100, props));
    listener.sweepStaleConnectSessions(3_000 + 10 * DAY_MS);
    listener.onStageCompleted(stageCompleted(10, 3_900));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("session_closed", app.getTag("_dd.spark.run_close_reason"));

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void aLongJobWhoseStagesKeepRunningIsNotSweptBetweenStages() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    Properties props = sessionJobProps("alice", SESSION_A);
    listener.onJobStart(jobStart(1, 3_000, props, 10));
    // The job's stage ends long after the job started; the sweep lands before the next stage.
    long stageEndMs = 3_000 + 2 * DAY_MS;
    listener.onStageSubmitted(stageSubmitted(10, stageEndMs - 1_000, props));
    listener.onStageCompleted(stageCompleted(10, stageEndMs));
    listener.sweepStaleConnectSessions(stageEndMs + 1_000);
    listener.onJobEnd(jobSucceeded(1, stageEndMs + 2_000));
    listener.onOtherEvent(
        new SparkListenerConnectSessionClosed(SESSION_A, "alice", stageEndMs + 3_000));
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("session_closed", app.getTag("_dd.spark.run_close_reason"));

    listener.finishApplication(stageEndMs + 9_000, null, 0, null);
  }

  @Test
  void aSessionWhoseJobEndIsAlsoLostIsSweptAfterADay() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    // Neither the job end nor the session close arrives.
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));

    listener.sweepStaleConnectSessions(3_000 + DAY_MS - 1);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    listener.sweepStaleConnectSessions(3_000 + DAY_MS);
    writer.waitForTraces(1);
    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));
    assertEquals(MILLISECONDS.toNanos(1_000), app.getDurationNano());

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void theSweepWaitsTwiceALongerServerSessionTimeout() throws Exception {
    SparkConf conf = new SparkConf(false);
    conf.set(AbstractDatadogSparkListener.CONNECT_SESSION_TIMEOUT, "2d");
    TestSparkListener listener = connectListener(conf);
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.sweepStaleConnectSessions(4_000 + 4 * DAY_MS - 1);
    assertTrue(spans(allReportedSpans(writer), "spark.application").isEmpty());

    listener.sweepStaleConnectSessions(4_000 + 4 * DAY_MS);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("stale", app.getTag("_dd.spark.run_close_reason"));

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void sessionsThatNeverExpireAreNotSwept() throws Exception {
    SparkConf conf = new SparkConf(false);
    conf.set(AbstractDatadogSparkListener.CONNECT_SESSION_TIMEOUT, "-1");
    TestSparkListener listener = connectListener(conf);
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.sweepStaleConnectSessions(4_000 + 1_000 * DAY_MS);
    listener.finishApplication(9_000, null, 0, null);
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("shutdown", app.getTag("_dd.spark.run_close_reason"));
  }

  @Test
  void aDriverOnlyCommandKeepsTheSessionActive() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onJobStart(jobStart(1, 3_000, sessionJobProps("alice", SESSION_A)));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    // A command such as a catalog lookup finishes without starting a job
    listener.onOtherEvent(
        new SparkListenerConnectOperationFinished(
            operationTag("alice", SESSION_A), 4_000 + 20 * HOUR_MS));
    listener.sweepStaleConnectSessions(4_000 + DAY_MS);
    listener.onOtherEvent(
        new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000 + DAY_MS));
    writer.waitForTraces(2);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    assertEquals("session_closed", app.getTag("_dd.spark.run_close_reason"));

    listener.finishApplication(6_000 + DAY_MS, null, 0, null);
  }

  @Test
  void sessionIdIsReadFromTheEndOfTheOperationTag() {
    assertEquals(SESSION_A, sessionIdFromJobTags(operationTag("alice", SESSION_A)));
    assertEquals(
        SESSION_A, sessionIdFromJobTags("client_tag," + operationTag("alice", SESSION_A) + ",x"));
    // A user ID may contain the tag's own markers.
    assertEquals(SESSION_A, sessionIdFromJobTags(operationTag("a_Session_b", SESSION_A)));
    assertEquals(SESSION_A, sessionIdFromJobTags(operationTag("a_Operation_b", SESSION_A)));
    assertEquals(SESSION_A, sessionIdFromJobTags(operationTag("", SESSION_A)));

    assertNull(sessionIdFromJobTags("client_tag,other_tag"));
    assertNull(sessionIdFromJobTags("SparkConnect_OperationTag_User_alice_Session__Operation_op"));
    assertNull(sessionIdFromJobTags("SparkConnect_SessionTag_User_alice_Session_" + SESSION_A));
    assertNull(SparkConnectSession.sessionIdFromJobProperties(new Properties()));
    assertNull(SparkConnectSession.sessionIdFromJobProperties(null));
  }

  @Test
  void aSessionJoinsTheOpenLineageParentTraceSetInItsOwnSettings() throws Exception {
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_B, "bob", 2_000));
    Properties props = withOpenlineageParent(sessionJobProps("alice", SESSION_A));
    listener.onJobStart(jobStart(1, 3_000, props));
    listener.onJobEnd(jobSucceeded(1, 3_500));
    listener.onJobStart(jobStart(2, 3_600, sessionJobProps("bob", SESSION_B)));
    listener.onJobEnd(jobSucceeded(2, 4_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_B, "bob", 5_000));
    writer.waitForTraces(4);

    List<DDSpan> all = allReportedSpans(writer);
    List<DDSpan> apps = spans(all, "spark.application");
    DDSpan appA = appForSession(apps, SESSION_A);
    OpenlineageParentContext parent = OpenlineageParentContext.from(props).get();
    // The trace ID that a batch application with the same SparkConf keys derives
    assertEquals("13959090542865903119", appA.getTraceId().toString());
    assertEquals(parent.getSpanId(), appA.getParentId());
    assertEquals(appA.getTraceId(), jobSpan(all, 1).getTraceId());
    assertEquals(appA.getSpanId(), jobSpan(all, 1).getParentId());
    assertEquals(OL_PARENT_RUN_ID, appA.getTag("openlineage_parent_run_id"));
    assertEquals(OL_ROOT_PARENT_JOB_NAME, appA.getTag("openlineage_root_parent_job_name"));

    DDSpan appB = appForSession(apps, SESSION_B);
    assertEquals(0, appB.getParentId());
    assertNotEquals(appA.getTraceId(), appB.getTraceId());
    assertNull(appB.getTag("openlineage_parent_run_id"));

    listener.finishApplication(9_000, null, 0, null);
  }

  @Test
  void withSpanLinksASessionLinksToItsOpenLineageParent() throws Exception {
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "true");
    TestSparkListener listener = connectListener();
    listener.onOtherEvent(new SparkListenerConnectSessionStarted(SESSION_A, "alice", 2_000));
    Properties props = withOpenlineageParent(sessionJobProps("alice", SESSION_A));
    listener.onJobStart(jobStart(1, 3_000, props));
    listener.onJobEnd(jobSucceeded(1, 3_500));
    listener.onOtherEvent(new SparkListenerConnectSessionClosed(SESSION_A, "alice", 5_000));
    writer.waitForTraces(2);

    List<DDSpan> all = allReportedSpans(writer);
    DDSpan app = onlySpan(all, "spark.application");
    OpenlineageParentContext parent = OpenlineageParentContext.from(props).get();
    assertEquals(0, app.getParentId());
    assertNotEquals(parent.getTraceId(), app.getTraceId());
    assertEquals(1, app.getLinks().size());
    assertEquals(parent.getTraceId(), app.getLinks().get(0).traceId());
    assertEquals(parent.getSpanId(), app.getLinks().get(0).spanId());
    assertEquals(app.getTraceId(), jobSpan(all, 1).getTraceId());
    assertEquals(app.getSpanId(), jobSpan(all, 1).getParentId());

    listener.finishApplication(9_000, null, 0, null);
  }

  // Helpers

  private static TestSparkListener connectListener() {
    // `false`: do not load spark.* system properties
    return connectListener(new SparkConf(false));
  }

  private static TestSparkListener connectListener(SparkConf conf) {
    return new TestSparkListener(conf, SystemTimeSource.INSTANCE);
  }

  /** Job properties of a Connect session's job, with model_name and an optional query_id. */
  private static Properties sessionJobProps(String userId, String sessionId, String queryId) {
    Properties props = sessionJobProps(userId, sessionId);
    props.setProperty("spark.datadog.tags.model_name", "model_a");
    props.setProperty("spark.datadog.tags.query_id", queryId);
    return props;
  }

  /** Spark Connect puts its operation tag in spark.job.tags, next to the client's own tags. */
  private static Properties sessionJobProps(String userId, String sessionId) {
    Properties props = new Properties();
    props.setProperty("spark.job.tags", "client_tag," + operationTag(userId, sessionId));
    return props;
  }

  /** The six keys the Airflow OpenLineage provider sets, here on a Connect session. */
  private static Properties withOpenlineageParent(Properties props) {
    props.setProperty(OPENLINEAGE_PARENT_RUN_ID, OL_PARENT_RUN_ID);
    props.setProperty(OPENLINEAGE_PARENT_JOB_NAMESPACE, "default");
    props.setProperty(OPENLINEAGE_PARENT_JOB_NAME, "dag-push-to-s3-spark.upload_to_s3");
    props.setProperty(OPENLINEAGE_ROOT_PARENT_RUN_ID, "01964820-5280-7674-b04e-82fbed085f39");
    props.setProperty(OPENLINEAGE_ROOT_PARENT_JOB_NAMESPACE, "default");
    props.setProperty(OPENLINEAGE_ROOT_PARENT_JOB_NAME, OL_ROOT_PARENT_JOB_NAME);
    return props;
  }

  private static String operationTag(String userId, String sessionId) {
    return "SparkConnect_OperationTag_User_"
        + userId
        + "_Session_"
        + sessionId
        + "_Operation_"
        + UUID.randomUUID();
  }

  private static String sessionIdFromJobTags(String jobTags) {
    Properties props = new Properties();
    props.setProperty("spark.job.tags", jobTags);
    return SparkConnectSession.sessionIdFromJobProperties(props);
  }

  private static DDSpan appForSession(List<DDSpan> apps, String sessionId) {
    return apps.stream()
        .filter(a -> sessionId.equals(a.getTag("spark_connect.session_id")))
        .findFirst()
        .orElseThrow(AssertionError::new);
  }

  private static DDSpan jobSpan(List<DDSpan> all, int jobId) {
    return spans(all, "spark.job").stream()
        .filter(j -> Integer.valueOf(jobId).equals(j.getTag("job_id")))
        .findFirst()
        .orElseThrow(AssertionError::new);
  }
}
