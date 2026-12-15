package datadog.trace.instrumentation.apachehttpclient5;

import static datadog.trace.instrumentation.apachehttpclient5.ApacheHttpClientDecorator.DECORATE;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import javax.annotation.Nullable;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.Message;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http.protocol.HttpCoreContext;

public class TraceContinuedFutureCallback<T> implements FutureCallback<T> {
  /**
   * Stands in for the callbacks of overlapping exchanges that share one consumer. Response heads
   * from that consumer can't be told apart, so none is recorded and each span falls back to its
   * result or context.
   */
  public static final TraceContinuedFutureCallback<Object> SHARED_CONSUMER =
      new TraceContinuedFutureCallback<>(null, null, null, null);

  private final ContextContinuation parentContinuation;
  private final AgentSpan clientSpan;
  private final HttpContext context;
  private final FutureCallback<T> delegate;

  /**
   * The response head as the server sent it, recorded when the exchange's consumer receives it;
   * null until then, or if the consumer isn't instrumented.
   */
  private volatile HttpResponse receivedResponse;

  /** Where this exchange's consumer is associated with it, until the exchange ends; or null. */
  @SuppressWarnings("rawtypes")
  private volatile ContextStore<AsyncResponseConsumer, TraceContinuedFutureCallback> consumerStore;

  private volatile AsyncResponseConsumer<?> consumer;

  public TraceContinuedFutureCallback(
      final ContextContinuation parentContinuation,
      final AgentSpan clientSpan,
      final HttpContext context,
      final FutureCallback<T> delegate) {
    this.parentContinuation = parentContinuation;
    this.clientSpan = clientSpan;
    this.context = context;
    // Note: this can be null in real life, so we have to handle this carefully
    this.delegate = delegate;
  }

  @Override
  public void completed(final T result) {
    detachFromConsumer();
    DECORATE.onResponse(clientSpan, extractHttpResponse(result));
    DECORATE.beforeFinish(clientSpan);
    clientSpan.finish(); // Finish span before calling delegate

    if (parentContinuation.context() == Context.root()) {
      completeDelegate(result);
    } else {
      try (final ContextScope scope = parentContinuation.resume()) {
        completeDelegate(result);
      }
    }
  }

  @Override
  public void failed(final Exception ex) {
    detachFromConsumer();
    DECORATE.onResponse(clientSpan, extractHttpResponse(null));
    DECORATE.onError(clientSpan, ex);
    DECORATE.beforeFinish(clientSpan);
    clientSpan.finish(); // Finish span before calling delegate

    if (parentContinuation.context() == Context.root()) {
      failDelegate(ex);
    } else {
      try (final ContextScope scope = parentContinuation.resume()) {
        failDelegate(ex);
      }
    }
  }

  @Override
  public void cancelled() {
    detachFromConsumer();
    DECORATE.onResponse(clientSpan, extractHttpResponse(null));
    DECORATE.beforeFinish(clientSpan);
    clientSpan.finish(); // Finish span before calling delegate

    if (parentContinuation.context() == Context.root()) {
      cancelDelegate();
    } else {
      try (final ContextScope scope = parentContinuation.resume()) {
        cancelDelegate();
      }
    }
  }

  /**
   * Records the response head the exchange's consumer received. A consumer may build its result
   * from it, even replace it (a custom consumer returning a synthesized response), so the span
   * prefers this head: it is the server's own answer to this exchange.
   */
  // public: called from advice inlined into the library's consumer classes, in other packages
  public void onResponseReceived(final HttpResponse response) {
    if (this != SHARED_CONSUMER) {
      // the last head wins: after a retry, it's from the attempt that completes the exchange
      receivedResponse = response;
    }
  }

  /**
   * Associates {@code consumer} with this exchange, so the head it receives is recorded here. If
   * another exchange using the same consumer is still in flight, the consumer is marked {@link
   * #SHARED_CONSUMER} instead.
   */
  // public: called from advice inlined into the library's client classes, in other packages
  @SuppressWarnings({"rawtypes", "unchecked"})
  public void attachTo(
      final ContextStore<AsyncResponseConsumer, TraceContinuedFutureCallback> store,
      final AsyncResponseConsumer<?> consumer) {
    final TraceContinuedFutureCallback owner = store.getOrPut(consumer, this);
    if (owner != this) {
      store.put(consumer, SHARED_CONSUMER);
    }
    this.consumer = consumer;
    this.consumerStore = store;
  }

  /**
   * Releases the consumer's association when the exchange ends, so a long-lived consumer doesn't
   * keep the finished exchange's span and callbacks. Clears the shared marker too: the exchanges
   * that saw it record nothing from the consumer anyway.
   */
  // public: called from advice inlined into the library's client classes, in other packages
  @SuppressWarnings("rawtypes")
  public void detachFromConsumer() {
    final ContextStore<AsyncResponseConsumer, TraceContinuedFutureCallback> store = consumerStore;
    final AsyncResponseConsumer<?> attached = consumer;
    if (store == null || attached == null) {
      return;
    }
    consumerStore = null;
    consumer = null;
    final TraceContinuedFutureCallback current = store.get(attached);
    if (current == this || current == SHARED_CONSUMER) {
      store.remove(attached);
    }
  }

  /** The response head recorded for this exchange; for tests. */
  @Nullable
  HttpResponse receivedResponse() {
    return receivedResponse;
  }

  private void completeDelegate(final T result) {
    if (delegate != null) {
      delegate.completed(result);
    }
  }

  private void failDelegate(final Exception ex) {
    if (delegate != null) {
      delegate.failed(ex);
    }
  }

  private void cancelDelegate() {
    if (delegate != null) {
      delegate.cancelled();
    }
  }

  @Nullable
  private HttpResponse extractHttpResponse(@Nullable Object futureResult) {
    return extractHttpResponse(receivedResponse, futureResult, context);
  }

  /**
   * Returns the response of this exchange: the head its consumer received, then the one carried by
   * the future result, then the context's.
   *
   * <p>The context is supplied by the application and may be shared across concurrent requests, in
   * which case its response attribute can belong to another in-flight exchange. It is only used
   * when neither of the others is available, such as a request cancelled or failed before any
   * response arrived.
   */
  @Nullable
  static HttpResponse extractHttpResponse(
      @Nullable HttpResponse receivedResponse,
      @Nullable Object futureResult,
      @Nullable HttpContext context) {
    if (receivedResponse != null) {
      return receivedResponse;
    }
    if (futureResult instanceof HttpResponse) {
      return (HttpResponse) futureResult;
    }
    if (futureResult instanceof Message) {
      Object head = ((Message<?, ?>) futureResult).getHead();
      if (head instanceof HttpResponse) {
        return (HttpResponse) head;
      }
    }
    if (context != null) {
      Object fromContext = context.getAttribute(HttpCoreContext.HTTP_RESPONSE);
      if (fromContext instanceof HttpResponse) {
        return (HttpResponse) fromContext;
      }
    }
    return null;
  }
}
