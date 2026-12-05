package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;

/**
 * CPA view of a future that is not a {@link CompletableFuture} (Guava, Netty): a stand-in that the
 * thread completing the foreign future completes, so the Waiter of {@link LogicalFutureState} names
 * the completing task, or 0 when the completer is outside the trace. Created only for a waiting or
 * listening task of a sampled trace; one per foreign future, shared by its waiters.
 */
public final class ForeignFutureBridge {
  public static final ContextStore.Factory<ForeignFutureBridge> FACTORY = ForeignFutureBridge::new;

  private final CompletableFuture<Void> future = new CompletableFuture<>();
  private final AtomicBoolean listening = new AtomicBoolean();

  private ForeignFutureBridge() {}

  /** The bridge of {@code foreign}, created by the first sampled waiter or listener. */
  public static <K> ForeignFutureBridge of(
      ContextStore<K, ForeignFutureBridge> bridges, K foreign) {
    return bridges.getOrCreate(foreign, FACTORY);
  }

  /**
   * Whether the caller must add a completion listener, that calls {@link #complete}, to the foreign
   * future: true once. It catches the completions that no hook of the library sees.
   */
  public boolean claimListener() {
    return listening.compareAndSet(false, true);
  }

  /**
   * Called by the hooks of the library's completion methods, before the future is completed and its
   * waiters are woken: the calling thread is the completer. A future nobody waited on or listened
   * to has no bridge.
   */
  public static <K> void onCompletion(ContextStore<K, ForeignFutureBridge> bridges, K foreign) {
    ForeignFutureBridge bridge = LogicalTasks.CONFIGURED ? bridges.get(foreign) : null;
    if (bridge != null) {
      bridge.complete();
    }
  }

  /** Completes the stand-in on the calling thread; later calls do nothing. */
  public void complete() {
    future.complete(null);
  }

  /** Links the completer of the foreign future to {@code listener}, the task it will start. */
  public void armListener(
      ContextStore<CompletableFuture, LogicalFutureState> store, LogicalTask listener) {
    LogicalFutureState.emitInput(store, listener.trace(), future, listener.id(), COMPLETE, 0, null);
  }

  /**
   * Starts the CPA wait of {@code waiting}, entered with {@link LogicalTasks#enterWait()}.
   *
   * @return the token to pass to {@link #exitWait}
   */
  public Object startWait(
      ContextStore<CompletableFuture, LogicalFutureState> store, LogicalTask waiting) {
    return new Wait(this, LogicalFutureState.onWaitStart(store, future, waiting));
  }

  /** A wait on the stand-in: the {@link LogicalFutureState#onWaitStart} token of one waiter. */
  private static final class Wait {
    final ForeignFutureBridge bridge;
    final Object token;

    Wait(ForeignFutureBridge bridge, Object token) {
      this.bridge = bridge;
      this.token = token;
    }
  }

  /**
   * Ends a wait entered with {@link LogicalTasks#enterWait()}, or started with {@link #startWait}:
   * the waiting task's segment reopens, with the edge from whoever completed the foreign future.
   */
  public static void exitWait(
      ContextStore<CompletableFuture, LogicalFutureState> store, @Nullable Object wait) {
    if (wait instanceof Wait) {
      Wait ended = (Wait) wait;
      LogicalTask waiting = LogicalFutureState.waitingTask(ended.token);
      LogicalTasks.exitWait(waiting != null ? waiting : ended.token);
      if (waiting != null) {
        LogicalFutureState.onWaitEnd(store, ended.bridge.future, ended.token);
      }
    } else if (wait != null) {
      LogicalTasks.exitWait(wait);
      if (wait instanceof LogicalTask) {
        LogicalTasks.endWait((LogicalTask) wait);
      }
    }
  }
}
