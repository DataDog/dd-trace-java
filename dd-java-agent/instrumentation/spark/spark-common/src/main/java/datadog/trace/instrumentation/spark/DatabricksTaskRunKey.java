package datadog.trace.instrumentation.spark;

import java.util.Objects;

/** Identifies one Databricks task run attempt. {@code jobRunId} may be null. */
final class DatabricksTaskRunKey {
  final String jobId;
  final String jobRunId;
  final int attempt;
  final String taskRunId;

  /** Optional parent metadata, not part of the run's identity. */
  final DatabricksParentContext injectedParent;

  DatabricksTaskRunKey(
      String jobId,
      String jobRunId,
      int attempt,
      String taskRunId,
      DatabricksParentContext injectedParent) {
    this.jobId = jobId;
    this.jobRunId = jobRunId;
    this.attempt = attempt;
    this.taskRunId = taskRunId;
    this.injectedParent = injectedParent;
  }

  /** Builds the Databricks parent context whose IDs the task run span links to. */
  DatabricksParentContext toParentContext() {
    return new DatabricksParentContext(jobId, jobRunId, taskRunId, attempt);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof DatabricksTaskRunKey)) {
      return false;
    }
    DatabricksTaskRunKey that = (DatabricksTaskRunKey) o;
    return attempt == that.attempt
        && Objects.equals(jobId, that.jobId)
        && Objects.equals(jobRunId, that.jobRunId)
        && Objects.equals(taskRunId, that.taskRunId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(jobId, jobRunId, attempt, taskRunId);
  }

  @Override
  public String toString() {
    return "DatabricksTaskRunKey{jobId="
        + jobId
        + ", jobRunId="
        + jobRunId
        + ", attempt="
        + attempt
        + ", taskRunId="
        + taskRunId
        + '}';
  }
}
