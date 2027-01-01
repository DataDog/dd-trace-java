package datadog.trace.api.appsec;

import datadog.trace.api.gateway.Flow;

/**
 * Minimal view of the AppSec request context accessible across module boundaries.
 */
public interface AppSecContext {
  boolean isManuallyKept();

  /**
   * Reports that an attempted AppSec block could not be committed or enforced.
   */
  void reportBlockFailure();

  /**
   * Reports that a {@code BlockResponseFunction} is about to try to commit the given blocking
   * action. Called from the default {@code (RequestContext, RequestBlockingAction)} overload of
   * {@code BlockResponseFunction}, which always follows it with {@link
   * #reportBlockOutcome(Flow.Action.RequestBlockingAction, boolean)}, even when the commit throws.
   * Implementations use it to keep the outcome of an in-progress commit from being resolved by a
   * request end that the commit itself triggers. The default implementation does nothing.
   *
   * @param action the blocking action about to be committed
   */
  default void reportBlockCommitStarted(Flow.Action.RequestBlockingAction action) {}

  /**
   * Reports whether the given blocking action was committed by a {@code BlockResponseFunction}.
   * Called once per commit attempt from the default {@code (RequestContext, RequestBlockingAction)}
   * overload of {@code BlockResponseFunction}, alongside {@link #reportBlockFailure()} on failure.
   * Implementations use it to resolve per-action outcomes, such as the block tag of the RASP {@code
   * rasp.rule.match} metric. For asynchronous {@code BlockResponseFunction}s, {@code committed ==
   * true} only means the blocking response was scheduled. The default implementation does nothing.
   *
   * @param action the blocking action that was attempted
   * @param committed the value returned by the {@code BlockResponseFunction}, or {@code false} if
   *     it threw
   */
  default void reportBlockOutcome(Flow.Action.RequestBlockingAction action, boolean committed) {}
}
