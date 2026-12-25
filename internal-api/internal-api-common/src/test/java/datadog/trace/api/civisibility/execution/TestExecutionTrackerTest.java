package datadog.trace.api.civisibility.execution;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TestExecutionTrackerTest {

  private static final class StubTracker implements TestExecutionTracker {
    @Override
    public ExecutionOutcome registerExecution(TestStatus status, long durationMillis) {
      return null;
    }

    @Override
    public boolean failedTestReplayApplicable() {
      return false;
    }
  }

  private static final class StubPolicy implements TestExecutionPolicy {
    private final boolean suppress;

    StubPolicy(boolean suppress) {
      this.suppress = suppress;
    }

    @Override
    public ExecutionOutcome registerExecution(TestStatus status, long durationMillis) {
      return null;
    }

    @Override
    public boolean failedTestReplayApplicable() {
      return false;
    }

    @Override
    public boolean applicable() {
      return false;
    }

    @Override
    public boolean suppressFailures() {
      return suppress;
    }
  }

  @Test
  void defaultTrackerMethods() {
    TestExecutionTracker tracker = new StubTracker();
    assertDoesNotThrow(() -> tracker.onExecutionStart(123456L));
    assertFalse(tracker.shouldPropagateFailure());
  }

  @Test
  void defaultPolicyMethods() {
    TestExecutionPolicy nonSuppressing = new StubPolicy(false);
    assertFalse(nonSuppressing.suppressFailures(10L));
    assertFalse(nonSuppressing.suppressCurrentFailure(10L));
    assertFalse(nonSuppressing.hasSuppressedFailure());
    assertFalse(nonSuppressing.suppressFailuresOnLastExecution());
    assertFalse(nonSuppressing.claimOncePerTestIdentity());

    TestExecutionPolicy suppressing = new StubPolicy(true);
    assertTrue(suppressing.suppressFailures(10L));
    assertTrue(suppressing.suppressCurrentFailure(10L));
  }
}
