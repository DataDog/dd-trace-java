package datadog.trace.instrumentation.netty4.promise;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import java.util.concurrent.CompletableFuture;

/** CPA completion tracking of a Netty promise for the task that blocks on it. */
public final class NettyCompletion {

  /** Completes the bridge on the thread that notifies the listeners of the completed promise. */
  static final class Bridge
      implements GenericFutureListener<Future<Object>>, SkipCompletableFutureContextCapture {
    private final ForeignFutureBridge bridge;

    Bridge(ForeignFutureBridge bridge) {
      this.bridge = bridge;
    }

    @Override
    public void operationComplete(Future<Object> future) {
      bridge.complete();
    }
  }

  /**
   * Enters a blocking {@code await} of a pending promise: the waiting task's segment ends, and the
   * task that completes the promise links to it at the wake, or 0 when the completer is outside the
   * trace.
   *
   * @return the token to pass to {@link ForeignFutureBridge#exitWait}
   */
  @SuppressWarnings("unchecked")
  public static Object enterWait(
      DefaultPromise<?> promise,
      ContextStore<DefaultPromise, ForeignFutureBridge> bridges,
      ContextStore<CompletableFuture, LogicalFutureState> store) {
    // a done promise returns without blocking
    Object wait = LogicalTasks.CONFIGURED && !promise.isDone() ? LogicalTasks.enterWait() : null;
    if (wait instanceof LogicalTask) {
      try {
        ForeignFutureBridge bridge = ForeignFutureBridge.of(bridges, promise);
        if (bridge.claimListener()) {
          ((Future<Object>) promise).addListener(new Bridge(bridge));
        }
        return bridge.startWait(store, (LogicalTask) wait);
      } catch (RuntimeException e) {
        return wait; // the wait must still end through exitWait
      }
    }
    return wait;
  }

  private NettyCompletion() {}
}
