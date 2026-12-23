package datadog.trace.instrumentation.spark;

import datadog.trace.api.DDTags;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.Locale;

/**
 * Application-level rollup: the task metrics, last job or SQL failure, and maximum executor count
 * that a {@code spark.application} span reports, whatever the application's scope.
 *
 * <p>Not thread-safe: callers must hold the listener monitor.
 */
final class SparkApplicationRollup {
  private final SparkAggregatedTaskMetrics metrics = new SparkAggregatedTaskMetrics();

  private boolean jobFailed = false;
  private String jobFailedMessage;
  private String jobFailedStackTrace;
  private boolean sqlFailed = false;
  private String sqlFailedMessage;
  private String sqlFailedStackTrace;
  private int maxExecutorCount;

  /** Starts {@code maxExecutorCount} at {@code initialExecutorCount}. */
  SparkApplicationRollup(int initialExecutorCount) {
    this.maxExecutorCount = initialExecutorCount;
  }

  /** Adds a completed stage's metrics to the application totals. */
  void stageCompleted(SparkAggregatedTaskMetrics stageMetrics) {
    metrics.accumulateStageMetrics(stageMetrics);
  }

  /**
   * Records a job end. A failure is kept only when its message is non-null and not a cancellation;
   * a success clears both the job and SQL failures.
   */
  void jobEnded(boolean failed, String errorMessage, String errorStackTrace) {
    if (failed) {
      if (isReportableFailure(errorMessage)) {
        jobFailed = true;
        jobFailedMessage = errorMessage;
        jobFailedStackTrace = errorStackTrace;
      }
    } else {
      jobFailed = false;
      sqlFailed = false;
    }
  }

  /** Records an SQL failure that may have no job, stage, or task events. */
  void sqlFailed(String message, String stackTrace) {
    sqlFailed = true;
    sqlFailedMessage = message;
    sqlFailedStackTrace = stackTrace;
  }

  /** Forgets a recorded SQL failure. */
  void clearSqlFailure() {
    sqlFailed = false;
    sqlFailedMessage = null;
    sqlFailedStackTrace = null;
  }

  /**
   * Records a failed SQL execution end. Like a job failure, it is kept only when its message is
   * non-null and not a cancellation.
   */
  void sqlExecutionFailed(String message, String stackTrace) {
    if (isReportableFailure(message)) {
      sqlFailed(message, stackTrace);
    }
  }

  private static boolean isReportableFailure(String message) {
    return message != null && !message.toLowerCase(Locale.ROOT).contains("cancelled");
  }

  /** Raises the maximum executor count to {@code currentExecutorCount} if it is higher. */
  void observeExecutorCount(int currentExecutorCount) {
    maxExecutorCount = Math.max(maxExecutorCount, currentExecutorCount);
  }

  /**
   * Sets the recorded job failure, otherwise the recorded SQL failure, as the span's error.
   *
   * @return true iff an error was set
   */
  boolean applyFailure(AgentSpan span) {
    if (jobFailed) {
      span.setError(true);
      span.setTag(DDTags.ERROR_TYPE, "Spark Application Failed");
      span.setTag(DDTags.ERROR_MSG, jobFailedMessage);
      span.setTag(DDTags.ERROR_STACK, jobFailedStackTrace);
      return true;
    }
    if (sqlFailed) {
      span.setError(true);
      span.setTag(DDTags.ERROR_TYPE, "Spark SQL Failed");
      span.setTag(DDTags.ERROR_MSG, sqlFailedMessage);
      span.setTag(DDTags.ERROR_STACK, sqlFailedStackTrace);
      return true;
    }
    return false;
  }

  /** Sets the aggregated task metrics and {@code spark.max_executor_count} on the span. */
  void applyMetrics(AgentSpan span) {
    metrics.setSpanMetrics(span);
    span.setMetric("spark.max_executor_count", maxExecutorCount);
  }
}
