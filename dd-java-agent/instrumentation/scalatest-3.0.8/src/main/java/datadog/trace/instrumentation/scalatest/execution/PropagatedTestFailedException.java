package datadog.trace.instrumentation.scalatest.execution;

import javax.annotation.Nullable;

/**
 * Wraps an earlier suppressed failure when a subsequent retry cancels or pends without any passing
 * execution, so ScalaTest reports a failure while {@code DatadogReporter} still records the retry
 * attempt as skipped.
 */
public class PropagatedTestFailedException extends RuntimeException {
  private final String skipReason;

  public PropagatedTestFailedException(@Nullable String skipReason, Throwable cause) {
    super(cause != null ? cause.getMessage() : "Previous test execution failed", cause);
    this.skipReason = skipReason;
  }

  @Nullable
  public String getSkipReason() {
    return skipReason;
  }
}
