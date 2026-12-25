package datadog.trace.instrumentation.testng.execution;

import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.tag.RetryReason;
import datadog.trace.instrumentation.testng.TestEventsHandlerHolder;
import datadog.trace.instrumentation.testng.TestNGUtils;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.testng.IRetryAnalyzer;
import org.testng.ITestResult;

public class RetryAnalyzer implements IRetryAnalyzer {

  private static final class InvocationState {
    TestExecutionPolicy executionPolicy;
    boolean suppressFailures;
    Throwable lastFailureThrowable;
    boolean willRetry;
  }

  private static final class PostRetryExecutionPolicy implements TestExecutionPolicy {
    private static final PostRetryExecutionPolicy NO_SUPPRESS_FAILURES =
        new PostRetryExecutionPolicy(false);
    private static final PostRetryExecutionPolicy SUPPRESS_FAILURES =
        new PostRetryExecutionPolicy(true);

    private final boolean suppressFailures;

    private PostRetryExecutionPolicy(boolean suppressFailures) {
      this.suppressFailures = suppressFailures;
    }

    @Override
    public ExecutionOutcome registerExecution(TestStatus status, long durationMillis) {
      boolean failureSuppressed = suppressFailures && status == TestStatus.fail;
      ExecutionAggregation aggregation = ExecutionAggregation.NONE.withExecution(status);
      TestStatus finalStatus = failureSuppressed ? TestStatus.pass : status;
      return new ExecutionOutcome() {
        @Override
        public boolean failureSuppressed() {
          return failureSuppressed;
        }

        @Override
        public boolean lastExecution() {
          return true;
        }

        @Override
        public ExecutionAggregation aggregation() {
          return aggregation;
        }

        @Nullable
        @Override
        public RetryReason retryReason() {
          return null;
        }

        @Nullable
        @Override
        public TestStatus finalStatus() {
          return finalStatus;
        }
      };
    }

    @Override
    public boolean applicable() {
      return false;
    }

    @Override
    public boolean suppressFailures() {
      return suppressFailures;
    }

    @Override
    public boolean suppressFailuresOnLastExecution() {
      return suppressFailures;
    }

    @Override
    public boolean failedTestReplayApplicable() {
      return false;
    }
  }

  private final ThreadLocal<InvocationState> invocationState = new ThreadLocal<>();

  private InvocationState getOrCreateState() {
    InvocationState state = invocationState.get();
    if (state == null) {
      state = new InvocationState();
      invocationState.set(state);
    }
    return state;
  }

  public void createExecutionPolicy(ITestResult result) {
    InvocationState state = getOrCreateState();
    if (state.executionPolicy == null) {
      TestEventsHandler<TestSuiteDescriptor, ITestResult> handler =
          TestEventsHandlerHolder.TEST_EVENTS_HANDLER;
      if (handler == null) {
        state.executionPolicy = PostRetryExecutionPolicy.NO_SUPPRESS_FAILURES;
        return;
      }
      TestIdentifier testIdentifier = TestNGUtils.toTestIdentifier(result);
      TestSourceData testSourceData = TestNGUtils.toTestSourceData(result);
      Collection<String> testTags = TestNGUtils.getGroups(result);
      state.executionPolicy =
          claimExecutionPolicy(
              handler, result.getInstance(), testIdentifier, testSourceData, testTags);
    }
  }

  private static TestExecutionPolicy claimExecutionPolicy(
      TestEventsHandler<TestSuiteDescriptor, ITestResult> handler,
      @Nullable Object instance,
      TestIdentifier testIdentifier,
      TestSourceData testSourceData,
      Collection<String> testTags) {
    ConcurrentHashMap<TestEventsHandlerHolder.PolicyClaimKey, Boolean> claims =
        TestEventsHandlerHolder.getPolicyClaims(handler);
    TestEventsHandlerHolder.PolicyClaimKey claimKey =
        new TestEventsHandlerHolder.PolicyClaimKey(instance, testIdentifier);
    TestExecutionPolicy[] claimed = new TestExecutionPolicy[1];
    Boolean suppressSubsequentFailures =
        claims.compute(
            claimKey,
            (key, existingSuppress) -> {
              if (existingSuppress != null) {
                return existingSuppress;
              }
              TestExecutionPolicy policy =
                  handler.executionPolicy(testIdentifier, testSourceData, testTags);
              claimed[0] = policy;
              return policy.suppressFailuresOnLastExecution();
            });
    if (claimed[0] != null) {
      return claimed[0];
    }
    return Boolean.TRUE.equals(suppressSubsequentFailures)
        ? PostRetryExecutionPolicy.SUPPRESS_FAILURES
        : PostRetryExecutionPolicy.NO_SUPPRESS_FAILURES;
  }

  @Override
  public boolean retry(ITestResult result) {
    if (TestEventsHandlerHolder.TEST_EVENTS_HANDLER == null) {
      return false;
    }
    createExecutionPolicy(result);
    return invocationState.get().executionPolicy.applicable();
  }

  public void setSuppressFailures(ITestResult result) {
    createExecutionPolicy(result);
    InvocationState state = invocationState.get();
    if (result.getStatus() == ITestResult.FAILURE && result.getThrowable() != null) {
      state.lastFailureThrowable = result.getThrowable();
    } else if (result.isSuccess()) {
      state.lastFailureThrowable = null;
    }
    state.suppressFailures = state.executionPolicy.suppressFailures();
  }

  public void setWillRetry(boolean willRetry) {
    InvocationState state = invocationState.get();
    if (state != null) {
      state.willRetry = willRetry;
    }
  }

  public boolean getAndResetSuppressFailures() {
    InvocationState state = invocationState.get();
    if (state == null) {
      return false;
    }
    boolean suppressFailures = state.suppressFailures;
    state.suppressFailures = false;
    return suppressFailures;
  }

  public boolean shouldPropagateFailure() {
    InvocationState state = invocationState.get();
    return state != null
        && state.executionPolicy != null
        && state.executionPolicy.shouldPropagateFailure();
  }

  public Throwable getAndResetLastFailureThrowable() {
    InvocationState state = invocationState.get();
    if (state == null) {
      return null;
    }
    Throwable throwable = state.lastFailureThrowable;
    state.lastFailureThrowable = null;
    return throwable;
  }

  public void finishAttempt() {
    InvocationState state = invocationState.get();
    if (state == null) {
      return;
    }
    if (state.willRetry) {
      state.willRetry = false;
      state.suppressFailures = false;
    } else {
      invocationState.remove();
    }
  }

  public TestExecutionTracker getExecutionTracker() {
    InvocationState state = invocationState.get();
    return state != null ? state.executionPolicy : null;
  }

  public static void modifyStatus(ITestResult result) {
    int status = result.getStatus();
    if (status != ITestResult.SUCCESS
        && status != ITestResult.FAILURE
        && status != ITestResult.SKIP
        && status != ITestResult.SUCCESS_PERCENTAGE_FAILURE) {
      return;
    }
    IRetryAnalyzer retryAnalyzer = TestNGUtils.getRetryAnalyzer(result);
    if (!(retryAnalyzer instanceof RetryAnalyzer)) {
      // test execution policies not injected
      return;
    }
    RetryAnalyzer ddRetryAnalyzer = (RetryAnalyzer) retryAnalyzer;

    if (status == ITestResult.FAILURE && ddRetryAnalyzer.getAndResetSuppressFailures()) {
      // "failed but within success percentage"
      result.setStatus(ITestResult.SUCCESS_PERCENTAGE_FAILURE);
    } else if (status == ITestResult.SKIP && ddRetryAnalyzer.shouldPropagateFailure()) {
      // An earlier failure was suppressed pending retry, and the retry skipped before any pass.
      Throwable failure = ddRetryAnalyzer.getAndResetLastFailureThrowable();
      result.setStatus(ITestResult.FAILURE);
      result.setThrowable(
          failure != null
              ? failure
              : new AssertionError("Previous test execution failed before retry was skipped"));
    }
    ddRetryAnalyzer.finishAttempt();
  }
}
