package datadog.trace.instrumentation.servlet5;

import static datadog.trace.api.KnownTags.TIMEOUT;
import static datadog.trace.instrumentation.servlet5.Servlet5Decorator.DECORATE;

import datadog.context.Context;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Finishes the {@code servlet.request} span created by {@link WebLogicServletInstrumentation} once
 * an async request completes. Jakarta twin of the javax {@code FinishAsyncDispatchListener},
 * without the dispatch-span handling that only applies to server instrumentations.
 */
public class FinishAsyncListener implements AsyncListener {
  private final AtomicBoolean activated;
  private final Context context;
  private final AgentSpan span;

  public FinishAsyncListener(final Context context, final AtomicBoolean activated) {
    this.context = context;
    this.span = AgentSpan.fromContext(context);
    this.activated = activated;
  }

  @Override
  public void onComplete(final AsyncEvent event) {
    if (activated.compareAndSet(false, true)) {
      ServletResponse resp = event.getSuppliedResponse();
      if (resp instanceof HttpServletResponse) {
        DECORATE.onResponse(span, (HttpServletResponse) resp);
      }
      ServletRequest req = event.getSuppliedRequest();
      if (null != req) {
        Object error = req.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        if (error instanceof Throwable) {
          DECORATE.onError(span, (Throwable) error);
        }
      }
      finish();
    }
  }

  @Override
  public void onTimeout(final AsyncEvent event) {
    if (activated.compareAndSet(false, true)) {
      if (Config.get().isServletAsyncTimeoutError()) {
        span.setError(true);
      }
      span.setTag(TIMEOUT, event.getAsyncContext().getTimeout());
      finish();
    }
  }

  @Override
  public void onError(final AsyncEvent event) {
    if (event.getThrowable() != null && activated.compareAndSet(false, true)) {
      DECORATE.onError(span, event.getThrowable());
      finish();
    }
  }

  /** Transfer the listener over to the new context. */
  @Override
  public void onStartAsync(final AsyncEvent event) {
    event.getAsyncContext().addListener(this);
  }

  private void finish() {
    DECORATE.beforeFinish(context);
    span.finish();
  }
}
