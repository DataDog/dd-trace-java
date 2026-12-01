package datadog.trace.instrumentation.okhttp3;

import datadog.appsec.api.blocking.BlockingException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;

/**
 * Wraps the user {@link Callback} of an async OkHttp call so that a request blocked by AppSec on
 * the dispatcher thread still completes the callback with {@link #onFailure}, exactly once.
 */
public final class AppSecBlockingCallback implements Callback {

  private final Call call;
  private final Callback delegate;

  /** Set once OkHttp or {@link #onBlocked} has signalled the delegate. */
  private final AtomicBoolean signalled = new AtomicBoolean();

  public AppSecBlockingCallback(final Call call, final Callback delegate) {
    this.call = call;
    this.delegate = delegate;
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
}
