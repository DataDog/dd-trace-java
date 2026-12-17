package datadog.trace.instrumentation.spark;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import datadog.trace.api.DDTags;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class SparkApplicationRollupTest {

  @Test
  void jobFailureSetsApplicationError() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.jobEnded(true, "Job aborted", "stack");

    AgentSpan span = mock(AgentSpan.class);
    assertTrue(rollup.applyFailure(span));

    verify(span).setError(true);
    verify(span).setTag(DDTags.ERROR_TYPE, "Spark Application Failed");
    verify(span).setTag(DDTags.ERROR_MSG, "Job aborted");
    verify(span).setTag(DDTags.ERROR_STACK, "stack");
  }

  @TableTest({
    "scenario   | message                     ",
    "lower case | Job 3 cancelled             ",
    "title case | Job 3 Cancelled as part of x",
    "upper case | JOB CANCELLED               "
  })
  void cancelledJobSetsNoError(String message) {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.jobEnded(true, message, "stack");

    AgentSpan span = mock(AgentSpan.class);
    assertFalse(rollup.applyFailure(span));
    verifyNoInteractions(span);
  }

  @Test
  void failedJobWithoutMessageSetsNoError() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.jobEnded(true, null, "stack");

    AgentSpan span = mock(AgentSpan.class);
    assertFalse(rollup.applyFailure(span));
    verifyNoInteractions(span);
  }

  @Test
  void cancelledJobKeepsEarlierFailure() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.jobEnded(true, "Job aborted", "stack");
    rollup.jobEnded(true, "Job 4 cancelled", "other stack");
    rollup.jobEnded(true, null, null);

    AgentSpan span = mock(AgentSpan.class);
    assertTrue(rollup.applyFailure(span));
    verify(span).setTag(DDTags.ERROR_MSG, "Job aborted");
    verify(span).setTag(DDTags.ERROR_STACK, "stack");
  }

  @Test
  void successfulJobClearsJobAndSqlFailures() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.jobEnded(true, "Job aborted", "job stack");
    rollup.sqlFailed("Table not found", "sql stack");
    rollup.jobEnded(false, null, null);

    AgentSpan span = mock(AgentSpan.class);
    assertFalse(rollup.applyFailure(span));
    verifyNoInteractions(span);
  }

  @Test
  void jobFailureTakesPrecedenceOverSqlFailure() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.sqlFailed("Table not found", "sql stack");
    rollup.jobEnded(true, "Job aborted", "job stack");

    AgentSpan span = mock(AgentSpan.class);
    assertTrue(rollup.applyFailure(span));

    verify(span).setTag(DDTags.ERROR_TYPE, "Spark Application Failed");
    verify(span).setTag(DDTags.ERROR_MSG, "Job aborted");
    verify(span).setTag(DDTags.ERROR_STACK, "job stack");
    verify(span, never()).setTag(DDTags.ERROR_TYPE, "Spark SQL Failed");
    verify(span, never()).setTag(DDTags.ERROR_MSG, "Table not found");
  }

  @Test
  void sqlFailureAloneSetsSqlError() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);
    rollup.sqlFailed("Table not found", "sql stack");

    AgentSpan span = mock(AgentSpan.class);
    assertTrue(rollup.applyFailure(span));

    verify(span).setError(true);
    verify(span).setTag(DDTags.ERROR_TYPE, "Spark SQL Failed");
    verify(span).setTag(DDTags.ERROR_MSG, "Table not found");
    verify(span).setTag(DDTags.ERROR_STACK, "sql stack");
    verify(span, never()).setTag(DDTags.ERROR_TYPE, "Spark Application Failed");
  }

  @Test
  void noFailureSetsNoError() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(0);

    AgentSpan span = mock(AgentSpan.class);
    assertFalse(rollup.applyFailure(span));
    verifyNoInteractions(span);
  }

  @Test
  void maxExecutorCountStartsAtInitialCount() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(4);
    rollup.observeExecutorCount(2);

    AgentSpan span = mock(AgentSpan.class);
    rollup.applyMetrics(span);
    verify(span).setMetric("spark.max_executor_count", 4);
  }

  @Test
  void maxExecutorCountKeepsHighestObservedCount() {
    SparkApplicationRollup rollup = new SparkApplicationRollup(1);
    rollup.observeExecutorCount(3);
    rollup.observeExecutorCount(7);
    rollup.observeExecutorCount(5);

    AgentSpan span = mock(AgentSpan.class);
    rollup.applyMetrics(span);
    verify(span).setMetric("spark.max_executor_count", 7);
  }
}
