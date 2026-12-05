package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.java.concurrent.ContinuationClaim.CLAIMED;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.trace.api.profiling.Timing;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import javax.annotation.Nullable;

public final class State {

  public static ContextStore.Factory<State> FACTORY = State::new;

  private static final AtomicReferenceFieldUpdater<State, ContextContinuation> CONTINUATION =
      AtomicReferenceFieldUpdater.newUpdater(
          State.class, ContextContinuation.class, "continuation");

  private volatile ContextContinuation continuation = null;

  private static final AtomicReferenceFieldUpdater<State, Timing> TIMING =
      AtomicReferenceFieldUpdater.newUpdater(State.class, Timing.class, "timing");

  private volatile Timing timing = null;

  // the CPA task that runs this future's work, kept past the run for the source of wait edges
  private volatile LogicalTask logicalTask = null;

  private State() {}

  public boolean captureAndSetContinuation(final Context context) {
    if (CONTINUATION.compareAndSet(this, null, CLAIMED)) {
      // it's a real pain to do this twice, and this can actually
      // happen systematically - WITHOUT RACES - because of broken
      // instrumentation, e.g. SetExecuteRunnableStateAdvice
      // "double instruments" calls to ScheduledExecutorService.submit/schedule
      //
      // lazy write is guaranteed to be seen by getAndSet
      CONTINUATION.lazySet(this, context.capture());
      return true;
    }
    return false;
  }

  /** Names the CPA task of the captured continuation after the task it was captured for. */
  public void describeLogicalTask(final Object task) {
    ContextContinuation continuation = CONTINUATION.get(this);
    LogicalTasks.describe(continuation, task);
    LogicalTask described = LogicalTasks.logicalTaskOf(continuation);
    if (described != null) {
      logicalTask = described;
    }
  }

  /** Marks the readiness of the CPA task of the captured continuation unknown: it awaits inputs. */
  public void deferLogicalTaskReadiness() {
    LogicalTasks.deferReady(CONTINUATION.get(this));
  }

  /**
   * Makes the CPA task of the captured continuation run as {@code inner}, the task of the work this
   * task wraps; with none, makes it another run of {@code previous} ({@link LogicalTasks#reuse})
   * and names it after {@code task} like {@link #describeLogicalTask}.
   */
  public void adoptOrDescribeLogicalTask(
      @Nullable final LogicalTask inner, @Nullable final LogicalTask previous, final Object task) {
    ContextContinuation continuation = CONTINUATION.get(this);
    LogicalTasks.adoptOrDescribe(continuation, inner, previous, task);
    LogicalTask own = LogicalTasks.logicalTaskOf(continuation);
    if (own != null) {
      logicalTask = own;
    }
  }

  /** Returns the CPA task that was captured to run this task's work, or {@code null}. */
  @Nullable
  public LogicalTask logicalTask() {
    return logicalTask;
  }

  /** Returns the id of the CPA task of the captured continuation, or 0. */
  public int logicalTaskId() {
    return LogicalTasks.taskIdOf(CONTINUATION.get(this));
  }

  public boolean setOrCancelContinuation(final ContextContinuation continuation) {
    if (CONTINUATION.compareAndSet(this, null, CLAIMED)) {
      // lazy write is guaranteed to be seen by getAndSet
      CONTINUATION.lazySet(this, continuation);
      return true;
    } else {
      continuation.release();
      return false;
    }
  }

  public void closeContinuation() {
    ContextContinuation continuation = getAndResetContinuation();
    if (null != continuation) {
      continuation.release();
    }
  }

  public Context getContext() {
    ContextContinuation continuation = CONTINUATION.get(this);
    if (null == continuation || CLAIMED == continuation) {
      return Context.root();
    }
    return continuation.context();
  }

  @Nullable
  public ContextContinuation getAndResetContinuation() {
    ContextContinuation continuation = CONTINUATION.get(this);
    if (null == continuation || CLAIMED == continuation) {
      return null;
    }
    return CONTINUATION.compareAndSet(this, continuation, null) ? continuation : null;
  }

  public void setTiming(Timing timing) {
    TIMING.lazySet(this, timing);
  }

  public boolean isTimed() {
    return TIMING.get(this) != null;
  }

  public void stopTiming() {
    Timing timing = TIMING.getAndSet(this, null);
    if (timing != null) {
      QueueTimerHelper.stopQueuingTimer(timing);
    }
  }
}
