package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.shouldCapture;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.ContinuationClaim.CLAIMED;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link ConcurrentState} models a {@link State} where there can be multiple threads racing to
 * activate spans and close them all from the same continuation. Only one thread will actually
 * succeed and do meaningful work in that span, and then close the span and continuation properly.
 */
public final class ConcurrentState {

  private static final Logger log = LoggerFactory.getLogger(ConcurrentState.class);

  public static ContextStore.Factory<ConcurrentState> FACTORY = ConcurrentState::new;

  private volatile ContextContinuation continuation = null;

  private static final AtomicReferenceFieldUpdater<ConcurrentState, ContextContinuation>
      CONTINUATION =
          AtomicReferenceFieldUpdater.newUpdater(
              ConcurrentState.class, ContextContinuation.class, "continuation");

  private ConcurrentState() {}

  @Nullable
  public static <K> ConcurrentState captureContinuation(
      ContextStore<K, ConcurrentState> contextStore, K key, Context context) {
    if (shouldCapture(context)) {
      final ConcurrentState state = contextStore.getOrCreate(key, FACTORY);
      if (!state.captureAndSetContinuation(context) && log.isDebugEnabled()) {
        log.debug(
            "continuation was already set for {} in context {}, no continuation captured.",
            key,
            context);
      }
      return state;
    } else {
      return null;
    }
  }

  @Nullable
  public static <K> ContextScope activateAndContinueContinuation(
      ContextStore<K, ConcurrentState> contextStore, K key) {
    final ConcurrentState state = contextStore.get(key);
    if (state == null) {
      return null;
    }
    return state.activateAndContinueContinuation();
  }

  /**
   * Activates like {@link #activateAndContinueContinuation()} for a call that cannot run the task,
   * only claim it and hand it to its executor ({@code dispatching}), so no CPA segment opens.
   */
  @Nullable
  public ContextScope activateForDispatch(boolean dispatching) {
    final ContextContinuation continuation = CONTINUATION.get(this);
    if (continuation != null && continuation != CLAIMED) {
      return LogicalTasks.resumeForDispatch(continuation, dispatching);
    }
    return null;
  }

  /** Whether the captured continuation carries a CPA task: only its trace is sampled. */
  public boolean carriesLogicalTask() {
    return CONTINUATION.get(this) instanceof LogicalTask.Holder;
  }

  public static <K> void closeScope(
      ContextStore<K, ConcurrentState> contextStore,
      K key,
      ContextScope scope,
      Throwable throwable) {
    closeScope(contextStore.get(key), scope, throwable);
  }

  /** Like {@link #closeScope(ContextStore, Object, ContextScope, Throwable)} on a fetched state. */
  public static void closeScope(
      @Nullable ConcurrentState state, ContextScope scope, Throwable throwable) {
    if (scope != null) {
      scope.close();
      return;
    }
    if (state == null) {
      return;
    }
    if (throwable != null) {
      // This might lead to the continuation being consumed early, but it's better to be safe if we
      // threw an Exception on entry
      state.cancelContinuation();
    }
  }

  public static <K> void cancelAndClearContinuation(
      ContextStore<K, ConcurrentState> contextStore, K key) {
    cancelAndClearContinuation(contextStore.get(key));
  }

  /** Like {@link #cancelAndClearContinuation(ContextStore, Object)} on a fetched state. */
  public static void cancelAndClearContinuation(@Nullable ConcurrentState state) {
    if (state != null) {
      state.cancelAndClearContinuation();
    }
  }

  /**
   * Records a stage built under a CPA task (its continuation carries one): names the task after
   * {@code callback} and makes it the producer of {@code dependent}. A stage built on completed
   * inputs ({@code immediate}) is dispatched now; any other is stamped when {@code tryFire}
   * dispatches it, or stays unknown when it runs inline.
   */
  public static void recordLogicalStage(
      ConcurrentState state,
      ContextStore<CompletableFuture, LogicalFutureState> futures,
      CompletableFuture<?> dependent,
      Object completion,
      Object callback,
      boolean immediate) {
    state.describeLogicalTask(callback);
    int taskId = state.logicalTaskId();
    if (taskId != 0) {
      if (!immediate) {
        state.deferLogicalTaskReadiness();
      }
      LogicalFutureState.recordStage(futures, dependent, taskId, completion);
    }
  }

  /**
   * Records a callback-less stage ({@code allOf}, {@code anyOf}, {@code thenCompose} relays) built
   * under a CPA task: not a task of its own, so it runs under its parent; a relay also makes {@code
   * dependent} complete with {@code source}.
   */
  public static void recordLogicalRelay(
      ConcurrentState state,
      ContextStore<CompletableFuture, LogicalFutureState> futures,
      boolean relay,
      CompletableFuture<?> dependent,
      CompletableFuture<?> source) {
    state.inlineLogicalTask();
    if (relay && LogicalTasks.hasLiveTraces()) {
      LogicalFutureState.recordRelay(futures, dependent, source);
    }
  }

  /**
   * Activates a fired stage that carries a CPA task: the call dispatches the task to its executor,
   * or claims it, without running it ({@code hadExecutor}, {@code wasClaimed}, or inputs still
   * {@code pending}), or runs it.
   */
  @Nullable
  public static ContextScope activateLogicalStage(
      ConcurrentState state, boolean hadExecutor, boolean wasClaimed, boolean pending) {
    if (hadExecutor || wasClaimed || pending) {
      // this call cannot run the callback, at most claim it and hand it to its executor
      return state.activateForDispatch(hadExecutor && !wasClaimed && !pending);
    }
    return state.activateAndContinueContinuation();
  }

  /** Names the CPA task of the captured continuation after the callback it will run. */
  public void describeLogicalTask(final Object callback) {
    LogicalTasks.describe(CONTINUATION.get(this), callback);
  }

  /** Returns the id of the CPA task of the captured continuation, or 0. */
  public int logicalTaskId() {
    return LogicalTasks.taskIdOf(CONTINUATION.get(this));
  }

  /** Marks the CPA task's readiness unknown: it waits on inputs and is stamped when dispatched. */
  public void deferLogicalTaskReadiness() {
    LogicalTasks.deferReady(CONTINUATION.get(this));
  }

  /** Runs the captured continuation's CPA task under its parent (internal relay completions). */
  public void inlineLogicalTask() {
    LogicalTasks.inline(CONTINUATION.get(this));
  }

  private boolean captureAndSetContinuation(final Context context) {
    if (CONTINUATION.compareAndSet(this, null, CLAIMED)) {
      // lazy write is guaranteed to be seen by getAndSet
      CONTINUATION.lazySet(this, context.capture().hold());
      return true;
    }
    return false;
  }

  @Nullable
  public ContextScope activateAndContinueContinuation() {
    final ContextContinuation continuation = CONTINUATION.get(this);
    if (continuation != null && continuation != CLAIMED) {
      return continuation.resume();
    }
    return null;
  }

  private void cancelContinuation() {
    final ContextContinuation continuation = CONTINUATION.get(this);
    if (continuation != null && continuation != CLAIMED) {
      continuation.release();
    }
  }

  private void cancelAndClearContinuation() {
    final ContextContinuation continuation = CONTINUATION.get(this);
    if (continuation != null && continuation != CLAIMED) {
      // We should never be able to reuse this state
      CONTINUATION.compareAndSet(this, continuation, CLAIMED);
      continuation.release();
    }
  }
}
