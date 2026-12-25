package datadog.trace.api.civisibility.execution;

/**
 * Extends {@link TestExecutionTracker} with decision methods that drive retry loops in test
 * framework instrumentations. Implementations are stateful: the return values of {@link
 * #applicable()} and {@link #suppressFailures()} change after each call to {@link
 * #registerExecution(TestStatus, long)}.
 *
 * @see TestExecutionTracker
 */
public interface TestExecutionPolicy extends TestExecutionTracker {

  /**
   * Must be called before the execution is registered by {@link
   * TestExecutionTracker#registerExecution(TestStatus, long)}.
   *
   * @return {@code true} if the next execution of the test will be altered in any way. This method
   *     is used to avoid unnecessary performance penalty: if it returns {@code false},
   *     instrumentation code needed to alter test behavior will be skipped.
   */
  boolean applicable();

  /**
   * Must be called before the execution is registered by {@link
   * TestExecutionTracker#registerExecution(TestStatus, long)}.
   *
   * @return {@code true} if failure of the next execution of the test should not affect build
   *     result
   */
  boolean suppressFailures();

  /**
   * Evaluates whether failure of the current execution with the given elapsed duration should not
   * affect build result. Must be called before the execution is registered by {@link
   * TestExecutionTracker#registerExecution(TestStatus, long)}.
   *
   * <p>Policies whose retry budget depends on execution duration override this method so that a
   * slow failing execution with no retries left is not suppressed.
   *
   * @param durationMillis elapsed execution duration in milliseconds
   * @return {@code true} if failure of the current execution should not affect build result
   */
  default boolean suppressFailures(long durationMillis) {
    return suppressFailures();
  }

  /**
   * Evaluates whether failure of the currently running execution should not affect build result,
   * using the span start timestamp recorded via {@link #onExecutionStart(long)} when available so
   * suppression and retry-budget registration measure the exact same interval.
   *
   * @param fallbackDurationMillis elapsed duration to use if {@link #onExecutionStart(long)} was
   *     not called for this execution
   * @return {@code true} if failure of the current execution should not affect build result
   */
  default boolean suppressCurrentFailure(long fallbackDurationMillis) {
    return suppressFailures(fallbackDurationMillis);
  }

  /**
   * Returns {@code true} when an earlier execution failed and was suppressed, no execution has
   * passed, no unsuppressed failure has been reported, and the policy does not suppress all
   * failures (such as quarantine). Used by frameworks that must decide before {@link
   * #registerExecution} whether to propagate an earlier suppressed failure on a skipped retry.
   */
  default boolean hasSuppressedFailure() {
    return false;
  }

  /**
   * Returns whether failure of the next execution must still be suppressed even if no further
   * retries can be executed (for example, when the test is quarantined or an earlier execution
   * already passed).
   */
  default boolean suppressFailuresOnLastExecution() {
    return false;
  }

  /**
   * Returns whether repeated framework-level invocations of the same test identity on one test
   * instance (such as TestNG {@code invocationCount}) should share a single policy claim so that
   * session-level detection thresholds are counted once.
   */
  default boolean claimOncePerTestIdentity() {
    return false;
  }
}
