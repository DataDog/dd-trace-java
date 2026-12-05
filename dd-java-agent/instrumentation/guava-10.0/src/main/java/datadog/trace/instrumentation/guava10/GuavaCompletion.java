package datadog.trace.instrumentation.guava10;

import com.google.common.util.concurrent.AbstractFuture;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** CPA completion tracking of a Guava future: who completes it, for its waiters and listeners. */
public final class GuavaCompletion {
  private static final Executor SAME_THREAD = new SameThread();

  /** Completes the bridge on the thread that runs the listeners of the completed future. */
  static final class Bridge implements Runnable, SkipCompletableFutureContextCapture {
    private final ForeignFutureBridge bridge;

    Bridge(ForeignFutureBridge bridge) {
      this.bridge = bridge;
    }

    @Override
    public void run() {
      bridge.complete();
    }
  }

  static final class SameThread implements Executor {
    @Override
    public void execute(Runnable command) {
      command.run();
    }
  }

  private static ForeignFutureBridge bridgeOf(
      AbstractFuture<?> future, ContextStore<AbstractFuture, ForeignFutureBridge> bridges) {
    ForeignFutureBridge bridge = ForeignFutureBridge.of(bridges, future);
    if (bridge.claimListener()) {
      future.addListener(new Bridge(bridge), SAME_THREAD);
    }
    return bridge;
  }

  /**
   * Names the caller of a completion method, entered before the waiters wake, as the completer. A
   * call on a done future lost and names nobody; one racing the winner may still be named.
   */
  public static void onCompletion(
      AbstractFuture<?> future, ContextStore<AbstractFuture, ForeignFutureBridge> bridges) {
    ForeignFutureBridge bridge = LogicalTasks.CONFIGURED ? bridges.get(future) : null;
    if (bridge != null && !future.isDone()) {
      bridge.complete();
    }
  }

  /**
   * A listener of a future still pending is a CPA task that starts when the future completes: its
   * readiness is unknown, and the completer's task (0 outside the trace) links to it.
   */
  public static void awaitCompletion(
      AbstractFuture<?> future,
      State listenerState,
      ContextStore<AbstractFuture, ForeignFutureBridge> bridges,
      ContextStore<CompletableFuture, LogicalFutureState> store) {
    LogicalTask listener = listenerState.logicalTask();
    if (listener == null || future.isDone()) {
      return;
    }
    listenerState.deferLogicalTaskReadiness();
    bridgeOf(future, bridges).armListener(store, listener);
  }

  /**
   * Enters a blocking {@code get} of a pending future: the waiting task's segment ends, and the
   * task that completes the future links to it at the wake.
   *
   * @return the token to pass to {@link ForeignFutureBridge#exitWait}
   */
  public static Object enterWait(
      AbstractFuture<?> future,
      ContextStore<AbstractFuture, ForeignFutureBridge> bridges,
      ContextStore<CompletableFuture, LogicalFutureState> store) {
    // a done future returns without blocking
    Object wait = LogicalTasks.CONFIGURED && !future.isDone() ? LogicalTasks.enterWait() : null;
    if (wait instanceof LogicalTask) {
      try {
        return bridgeOf(future, bridges).startWait(store, (LogicalTask) wait);
      } catch (RuntimeException e) {
        return wait; // the wait must still end through exitWait
      }
    }
    return wait;
  }

  private GuavaCompletion() {}
}
