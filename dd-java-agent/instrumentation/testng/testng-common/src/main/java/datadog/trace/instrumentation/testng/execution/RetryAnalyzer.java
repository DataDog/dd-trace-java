package datadog.trace.instrumentation.testng.execution;

import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.instrumentation.testng.TestEventsHandlerHolder;
import datadog.trace.instrumentation.testng.TestNGUtils;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Collection;
import org.testng.IRetryAnalyzer;
import org.testng.ITestResult;

public class RetryAnalyzer implements IRetryAnalyzer {

  private volatile TestExecutionPolicy executionPolicy;

  @SuppressFBWarnings(
      value = "AT_STALE_THREAD_WRITE_OF_PRIMITIVE",
      justification = "the field is confined to a single thread")
  private boolean suppressFailures;

  private Throwable lastFailureThrowable;

  public void createExecutionPolicy(ITestResult result) {
    if (executionPolicy == null) {
      synchronized (this) {
        if (executionPolicy == null) {
          TestIdentifier testIdentifier = TestNGUtils.toTestIdentifier(result);
          TestSourceData testSourceData = TestNGUtils.toTestSourceData(result);
          Collection<String> testTags = TestNGUtils.getGroups(result);
          executionPolicy =
              TestEventsHandlerHolder.TEST_EVENTS_HANDLER.executionPolicy(
                  testIdentifier, testSourceData, testTags);
        }
      }
    }
  }

  @Override
  public boolean retry(ITestResult result) {
    if (TestEventsHandlerHolder.TEST_EVENTS_HANDLER == null) {
      return false;
    }
    createExecutionPolicy(result);
    return executionPolicy.applicable();
  }

  public void setSuppressFailures(ITestResult result) {
    createExecutionPolicy(result);
    if (result.getStatus() == ITestResult.FAILURE && result.getThrowable() != null) {
      lastFailureThrowable = result.getThrowable();
    } else if (result.isSuccess()) {
      lastFailureThrowable = null;
    }
    suppressFailures = executionPolicy.suppressFailures();
  }

  public boolean getAndResetSuppressFailures() {
    boolean suppressFailures = this.suppressFailures;
    this.suppressFailures = false;
    return suppressFailures;
  }

  public boolean shouldPropagateFailure() {
    return executionPolicy != null && executionPolicy.shouldPropagateFailure();
  }

  public Throwable getAndResetLastFailureThrowable() {
    Throwable throwable = this.lastFailureThrowable;
    this.lastFailureThrowable = null;
    return throwable;
  }

  public TestExecutionTracker getExecutionTracker() {
    return executionPolicy;
  }

  public static void modifyStatus(ITestResult result) {
    IRetryAnalyzer retryAnalyzer = TestNGUtils.getRetryAnalyzer(result);
    if (!(retryAnalyzer instanceof RetryAnalyzer)) {
      // test execution policies not injected
      return;
    }
    RetryAnalyzer ddRetryAnalyzer = (RetryAnalyzer) retryAnalyzer;

    if (result.getStatus() == ITestResult.FAILURE
        && ddRetryAnalyzer.getAndResetSuppressFailures()) {
      // "failed but within success percentage"
      result.setStatus(ITestResult.SUCCESS_PERCENTAGE_FAILURE);
    } else if (result.getStatus() == ITestResult.SKIP && ddRetryAnalyzer.shouldPropagateFailure()) {
      // An earlier failure was suppressed pending retry, and the retry skipped before any pass.
      Throwable failure = ddRetryAnalyzer.getAndResetLastFailureThrowable();
      result.setStatus(ITestResult.FAILURE);
      result.setThrowable(
          failure != null
              ? failure
              : new AssertionError("Previous test execution failed before retry was skipped"));
    }
  }
}
