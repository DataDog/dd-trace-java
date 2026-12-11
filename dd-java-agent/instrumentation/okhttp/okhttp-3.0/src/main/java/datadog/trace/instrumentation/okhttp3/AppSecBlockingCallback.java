package datadog.trace.instrumentation.okhttp3;

import datadog.appsec.api.blocking.BlockingException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps the user {@link Callback} of an async OkHttp call so that a request blocked by AppSec on
 * the dispatcher thread still completes the callback with {@link #onFailure}, exactly once.
 */
public final class AppSecBlockingCallback implements Callback {
  private static final Logger LOGGER = LoggerFactory.getLogger(AppSecBlockingCallback.class);
  private final Call call;
  private final Callback delegate;
  /**
   * Thread running {@code enqueue} for this call, only while that {@code enqueue} is running.
   */
  private volatile Thread enqueueThread;
  /**
   * Set once OkHttp or {@link #onBlocked} has signalled the delegate.
   */
  private final AtomicBoolean signalled = new AtomicBoolean();

  public AppSecBlockingCallback(final Call call, final Callback delegate) {
    this.call = call;
    this.delegate = delegate;
  }

  /**
   * Marks the start of {@code enqueue} for this call on the current thread.
   */
  public void enterEnqueue() {
    enqueueThread = Thread.currentThread();
  }

  /**
   * Marks the end of {@code enqueue} for this call, whether it returned or threw.
   */
  public void exitEnqueue() {
    enqueueThread = null;
  }

  /**
   * Whether the current thread is running the call inline inside its {@code enqueue}, which happens
   * when the dispatcher executor runs it on the caller thread (direct executor, {@code
   * CallerRunsPolicy}). That thread can be the server request thread, so a {@link
   * BlockingException} must propagate there.
   */
  public boolean isRunningInsideEnqueue() {
    return Thread.currentThread() == enqueueThread;
  }

  @Override
  public void onFailure(final Call call, final IOException e) {
    signalled.set(true);
    delegate.onFailure(call, e);
  }

  @Override
  public void onResponse(final Call call, final Response response) throws IOException {
    signalled.set(true);
    delegate.onResponse(call, response);
  }

  /**
   * Completes the delegate with an {@link IOException} caused by {@code e}, unless it was already
   * signalled. Exceptions thrown by the delegate are propagated.
   */
  public void onBlocked(final BlockingException e) {
    if (signalled.compareAndSet(false, true)) {
      delegate.onFailure(call, new IOException("Blocked request (for http downstream request)", e));
    }
  }

  /**
   * Logs a {@link BlockingException} that the async call does not rethrow, so that a block that the
   * server did not apply (no block response handler) still leaves a trace. Never throws.
   */
  public void onCleared(final BlockingException e) {
    try {
      LOGGER.debug("Async OkHttp call blocked by AppSec, the exception is not rethrown", e);
    } catch (final Throwable ignored) {
      // logging must not replace the result of the call
    }
  }
}
