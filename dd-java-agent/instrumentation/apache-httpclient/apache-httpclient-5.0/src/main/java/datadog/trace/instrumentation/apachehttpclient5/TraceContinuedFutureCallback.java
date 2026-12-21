package datadog.trace.instrumentation.apachehttpclient5;

import static datadog.trace.instrumentation.apachehttpclient5.ApacheHttpClientDecorator.DECORATE;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.lang.ref.WeakReference;
import javax.annotation.Nullable;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.Message;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http.protocol.HttpCoreContext;

public class TraceContinuedFutureCallback<T> implements FutureCallback<T> {
  /**
   * Marks a consumer that more than one exchange has used, at the same time or one after another.
   * Its response heads can't be tied to one exchange, so none is recorded and each span falls back
   * to its result or context. The mark stays for the consumer's lifetime.
   *
   * <p>A plain {@code Object}, not a callback: in the weak-map fallback the store holds its values
   * strongly, and a value whose class the application's loader defined would pin that loader, and
   * through any static that caches the consumer, keep the weak key alive.
   */
  public static final Object REUSED_CONSUMER = new Object();

  private final ContextContinuation parentContinuation;
  private final AgentSpan clientSpan;
  private final HttpContext context;
  private final FutureCallback<T> delegate;

  /**
   * A snapshot of the response head the exchange's consumer received: the server's status and
   * headers, detached from the live response a consumer may later rewrite. Null until then, after
   * the exchange ends, or if the consumer isn't instrumented or is reused.
   */
  private volatile HttpResponse receivedResponse;

  /** Set while this exchange's consumer is in {@code consumeResponse}, to skip nested calls. */
  private volatile boolean consuming;

  /** Set when the exchange ends; heads delivered after that are ignored. */
  private volatile boolean ended;

  /** Where this exchange owns its consumer, until it ends; or null. */
  @SuppressWarnings("rawtypes")
  private volatile ContextStore<AsyncResponseConsumer, Object> consumerStore;

  /** Weak, so an exchange dropped without a terminal callback doesn't keep its consumer alive. */
  private volatile WeakReference<AsyncResponseConsumer<?>> consumer;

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
    endExchange();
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
    endExchange();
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
    endExchange();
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
   * Records a snapshot of the response head the exchange's consumer received, if this is the
   * outermost {@code consumeResponse} call; returns whether it did, so the caller pairs it with
   * {@link #endConsume()}. A nested call (a consumer passing a replacement head to {@code super})
   * leaves the server's head in place; a later call, from a retry, replaces it.
   */
  boolean beginConsume(final HttpResponse response) {
    if (ended || consuming) {
      return false;
    }
    consuming = true;
    receivedResponse = snapshot(response);
    return true;
  }

  /**
   * {@link #beginConsume(HttpResponse)} for the value the context store holds for a consumer:
   * returns the exchange's callback if it recorded {@code response}, to pass to {@link
   * #endConsume()}, or null if the value isn't a callback (none, or {@link #REUSED_CONSUMER}) or it
   * didn't record.
   */
  // public: called from advice inlined into the library's consumer classes, in other packages
  @Nullable
  public static TraceContinuedFutureCallback<?> beginConsume(
      @Nullable final Object owner, @Nullable final HttpResponse response) {
    if (owner instanceof TraceContinuedFutureCallback && response != null) {
      final TraceContinuedFutureCallback<?> callback = (TraceContinuedFutureCallback<?>) owner;
      if (callback.beginConsume(response)) {
        return callback;
      }
    }
    return null;
  }

  // public: called from advice inlined into the library's consumer classes, in other packages
  public void endConsume() {
    consuming = false;
  }

  /**
   * The status and headers of {@code response}, detached from it. Headers are immutable, and
   * setting one replaces the object, so sharing them keeps the snapshot intact.
   */
  static HttpResponse snapshot(final HttpResponse response) {
    final BasicHttpResponse snapshot =
        new BasicHttpResponse(response.getCode(), response.getReasonPhrase());
    snapshot.setHeaders(response.getHeaders());
    return snapshot;
  }

  /**
   * Associates {@code consumer} with this exchange, so the head it receives is recorded here. A
   * consumer another exchange has already used is marked {@link #REUSED_CONSUMER} instead.
   */
  // public: called from advice inlined into the library's client classes, in other packages
  @SuppressWarnings("rawtypes")
  public void attachTo(
      final ContextStore<AsyncResponseConsumer, Object> store,
      final AsyncResponseConsumer<?> consumer) {
    final Object owner = store.getOrPut(consumer, this);
    if (owner != this) {
      store.put(consumer, REUSED_CONSUMER);
      return;
    }
    this.consumer = new WeakReference<AsyncResponseConsumer<?>>(consumer);
    this.consumerStore = store;
  }

  /**
   * Ends the exchange's capture: later heads are ignored, and the consumer is marked {@link
   * #REUSED_CONSUMER}, so no later exchange that uses it records a head from it.
   */
  // public: called from advice inlined into the library's client classes, in other packages
  @SuppressWarnings("rawtypes")
  public void endExchange() {
    ended = true;
    final ContextStore<AsyncResponseConsumer, Object> store = consumerStore;
    final WeakReference<AsyncResponseConsumer<?>> ref = consumer;
    consumerStore = null;
    consumer = null;
    final AsyncResponseConsumer<?> attached = ref == null ? null : ref.get();
    if (store != null && attached != null) {
      store.put(attached, REUSED_CONSUMER);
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

  /** Selects this exchange's response, and clears the snapshot: it's needed only once. */
  @Nullable
  private HttpResponse extractHttpResponse(@Nullable Object futureResult) {
    final HttpResponse received = receivedResponse;
    receivedResponse = null;
    return extractHttpResponse(received, futureResult, context);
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
