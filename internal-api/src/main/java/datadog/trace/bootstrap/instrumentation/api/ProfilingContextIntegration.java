// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.api;

import datadog.context.Context;
import datadog.trace.api.EndpointCheckpointer;
import datadog.trace.api.EndpointTracker;
import datadog.trace.api.Stateful;
import datadog.trace.api.profiling.Profiling;
import datadog.trace.api.profiling.ProfilingContextAttribute;
import datadog.trace.api.profiling.ProfilingScope;
import datadog.trace.api.profiling.Timer;
import datadog.trace.api.profiling.Timing;

public interface ProfilingContextIntegration extends Profiling, EndpointCheckpointer, Timer {
  /**
   * invoked when the profiler is started, implementations must not initialise JFR before this is
   * called.
   */
  default void onStart() {}

  /** Invoked when a trace first propagates to a thread */
  default void onAttach() {}

  /** Invoked when a thread exits */
  default void onDetach() {}

  /**
   * Binds {@code context} to profiler state associated with the current carrier thread.
   *
   * <p>The default implementation is a no-op. Integrations that return {@code true} from {@link
   * #isThreadContextBindingRequired()} must override this method and treat {@link Context#root()}
   * as clearing the current binding.
   *
   * @param context context to bind
   */
  default void setContext(Context context) {}

  /** Whether profiler context must be rebound when a virtual thread changes carrier threads. */
  default boolean isThreadContextBindingRequired() {
    return false;
  }

  default Stateful newScopeState(ProfilerContext profilerContext) {
    return Stateful.DEFAULT;
  }

  /** Returns the sink for critical-path (CPA) events, or {@link LogicalTaskSink#NOOP}. */
  default LogicalTaskSink logicalTaskSink() {
    return LogicalTaskSink.NOOP;
  }

  default int encode(CharSequence constant) {
    return 0;
  }

  default int encodeOperationName(CharSequence constant) {
    return 0;
  }

  default int encodeResourceName(CharSequence constant) {
    return 0;
  }

  /**
   * Called before the current thread enters {@code LockSupport.park*}.
   *
   * @return {@code true} when the integration accepted the entry dispatch and therefore requires a
   *     matching {@link #parkExit(long, long)}, even if profiling stops before the park returns
   */
  default boolean parkEnter() {
    return false;
  }

  /** Completes a {@code LockSupport.park*} dispatch accepted by {@link #parkEnter()}. */
  default void parkExit(long blocker, long unblockingSpanId) {}

  /**
   * Whether {@code LockSupport.unpark} callers should record best-effort span attribution for the
   * target thread. This is a cheap gate on a very hot path: when it returns {@code false} the
   * instrumentation skips the active span lookup entirely.
   *
   * @return {@code true} when a subsequent {@link #parkExit(long, long)} could consume the recorded
   *     unblocking span id
   */
  default boolean isUnparkAttributionEnabled() {
    return false;
  }

  /**
   * Starts a synchronous TaskBlock interval on the current platform thread.
   *
   * @return an opaque token for {@link #endTaskBlock(long, long, long)}, or {@code 0} when the
   *     interval was not accepted
   */
  default long beginTaskBlock() {
    return 0L;
  }

  /**
   * Completes a TaskBlock interval accepted by {@link #beginTaskBlock()}.
   *
   * @param token nonzero token returned by {@code beginTaskBlock}
   * @param blocker identity hash of the blocking object, or {@code 0} when absent
   * @param unblockingSpanId span that ended the interval, or {@code 0} when unavailable
   * @return whether the native interval was completed and emitted
   */
  default boolean endTaskBlock(long token, long blocker, long unblockingSpanId) {
    return false;
  }

  /**
   * Counts an unpark target that got no state because the tracer's bounded unpark-state map was
   * full, so its park cannot name its unparker.
   */
  default void unparkStateRefused() {}

  /** {@link #recordTracedTaskBlock} state of a {@code LockSupport.park*} wait. */
  int TRACED_WAIT_PARK = 4;

  /**
   * {@code unblockingTaskId} of a park that a thread running no task of the waiting task's trace
   * ended. A timeout or an interrupt reports {@code 0}. Readers that only link tasks above 0 skip
   * it.
   */
  int UNBLOCKED_OUTSIDE_TRACE = -1;

  /** {@link #recordTracedTaskBlock} state of a {@code Thread.sleep}. */
  int TRACED_WAIT_SLEEP = 7;

  /**
   * Whether waits of a sampled critical-path-analysis task are reported through {@link
   * #recordTracedTaskBlock}. A cheap gate: when it returns {@code false} the instrumentation skips
   * the wait entirely.
   */
  default boolean isTracedTaskBlockEnabled() {
    return false;
  }

  /**
   * Records a wait of the current thread inside a trace context as a TaskBlock that names the
   * waiting task and the task that ended the wait.
   *
   * @param state a {@code TRACED_WAIT_*} constant
   * @param elapsedNanos wait duration measured with {@code System.nanoTime()}
   * @param blocker identity hash of the blocking object, or {@code 0}
   * @param unblockingSpanId span that ended the wait, or {@code 0}
   * @param blockedTaskId CPA task of the waiting thread, or {@code 0}
   * @param unblockingTaskId CPA task of the same trace that ended the wait, {@link
   *     #UNBLOCKED_OUTSIDE_TRACE} when a thread outside the trace ended a park, or {@code 0}
   * @return whether the interval was recorded
   */
  default boolean recordTracedTaskBlock(
      int state,
      long elapsedNanos,
      long blocker,
      long unblockingSpanId,
      int blockedTaskId,
      int unblockingTaskId) {
    return false;
  }

  String name();

  /**
   * Registers a one-shot callback to run once this integration is actually able to label context;
   * runs inline if already available, or never if a deferred construction fails.
   */
  default void whenAvailable(Runnable callback) {
    callback.run();
  }

  final class NoOp implements ProfilingContextIntegration {

    public static final ProfilingContextIntegration INSTANCE =
        new ProfilingContextIntegration.NoOp();

    @Override
    public ProfilingContextAttribute createContextAttribute(String attribute) {
      return ProfilingContextAttribute.NoOp.INSTANCE;
    }

    @Override
    public ProfilingScope newScope() {
      return ProfilingScope.NO_OP;
    }

    @Override
    public void onAttach() {}

    @Override
    public void onDetach() {}

    @Override
    public String name() {
      return "none";
    }

    @Override
    public void onRootSpanFinished(AgentSpan rootSpan, EndpointTracker tracker) {}

    @Override
    public EndpointTracker onRootSpanStarted(AgentSpan rootSpan) {
      return EndpointTracker.NO_OP;
    }

    @Override
    public Timing start(TimerType type) {
      return Timing.NoOp.INSTANCE;
    }
  }
}
