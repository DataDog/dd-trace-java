package datadog.trace.instrumentation.weblogic;

import static datadog.trace.api.KnownTags.TIMEOUT;
import static datadog.trace.instrumentation.weblogic.WebLogicServletDecorator.DECORATE;

import datadog.context.Context;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import jakarta.servlet.AsyncContext;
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
  /**
   * Request attribute holding the span context while {@link WebLogicServletInstrumentation} still
   * has to finish the span itself. {@link #register} removes it once this listener takes over.
   */
  static final String PENDING_CONTEXT_ATTRIBUTE = "datadog.weblogic.servlet.pending-context";

  private final AtomicBoolean activated = new AtomicBoolean();
  private final Context context;
  private final AgentSpan span;
  private final ServletRequest request;
  private final ServletResponse response;

  private FinishAsyncListener(
      final Context context, final ServletRequest request, final ServletResponse response) {
    this.context = context;
    this.span = AgentSpan.fromContext(context);
    this.request = request;
    this.response = response;
  }

  /**
   * Hands the span over to a new listener when the request enters async mode, so the span stays
   * open until the async cycle ends even if {@code dispatch()} or {@code complete()} is called
   * before the servlet returns. The listener keeps the request and response, which {@link
   * AsyncEvent} does not supply for listeners added without them.
   */
  public static void register(final ServletRequest request, final AsyncContext asyncContext) {
    final Object pending = request.getAttribute(PENDING_CONTEXT_ATTRIBUTE);
    if (!(pending instanceof Context)) {
      return; // not our span, or a listener is already registered
    }
    asyncContext.addListener(
        new FinishAsyncListener((Context) pending, request, asyncContext.getResponse()));
    request.removeAttribute(PENDING_CONTEXT_ATTRIBUTE);
  }

  @Override
  public void onComplete(final AsyncEvent event) {
    if (activated.compareAndSet(false, true)) {
      if (response instanceof HttpServletResponse) {
        DECORATE.onResponse(span, (HttpServletResponse) response);
      }
      Object error = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
      if (error instanceof Throwable) {
        DECORATE.onError(span, (Throwable) error);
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
