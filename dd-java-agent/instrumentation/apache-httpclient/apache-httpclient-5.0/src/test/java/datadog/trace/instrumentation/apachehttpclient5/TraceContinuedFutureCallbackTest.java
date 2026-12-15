package datadog.trace.instrumentation.apachehttpclient5;

import static datadog.trace.instrumentation.apachehttpclient5.TraceContinuedFutureCallback.extractHttpResponse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.Message;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.entity.StringAsyncEntityConsumer;
import org.apache.hc.core5.http.nio.support.BasicResponseConsumer;
import org.apache.hc.core5.http.protocol.BasicHttpContext;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http.protocol.HttpCoreContext;
import org.junit.jupiter.api.Test;

class TraceContinuedFutureCallbackTest {

  /**
   * A custom consumer can return a response it made up, such as a 200 for the server's 404; the
   * head the consumer received is the server's answer, so it wins.
   */
  @Test
  void receivedHeadWinsOverASynthesizedResult() {
    HttpResponse received = new BasicHttpResponse(404);
    HttpResponse synthesized = new BasicHttpResponse(200);

    assertSame(received, extractHttpResponse(received, synthesized, contextWith(received)));
  }

  @Test
  void receivedHeadWinsOverSharedContextResponse() {
    HttpResponse received = new BasicHttpResponse(404);

    assertSame(
        received, extractHttpResponse(received, null, contextWith(new BasicHttpResponse(503))));
  }

  @Test
  void resultResponseWinsOverSharedContextResponse() {
    HttpResponse own = new BasicHttpResponse(200);
    // a context shared across concurrent requests can hold another exchange's response
    HttpContext shared = contextWith(new BasicHttpResponse(503));

    assertSame(own, extractHttpResponse(null, own, shared));
  }

  @Test
  void messageResultHeadWinsOverSharedContextResponse() {
    HttpResponse own = new BasicHttpResponse(200);
    HttpContext shared = contextWith(new BasicHttpResponse(503));

    assertSame(own, extractHttpResponse(null, new Message<>(own, "body"), shared));
  }

  @Test
  void contextResponseUsedWhenResultCarriesNoResponse() {
    HttpResponse fromContext = new BasicHttpResponse(200);
    HttpContext context = contextWith(fromContext);

    assertSame(fromContext, extractHttpResponse(null, "body", context));
  }

  @Test
  void contextResponseUsedWhenThereIsNoResult() {
    // failed() and cancelled() have no result
    HttpResponse fromContext = new BasicHttpResponse(200);

    assertSame(fromContext, extractHttpResponse(null, null, contextWith(fromContext)));
  }

  @Test
  void noResponseWhenNeitherResultNorContextCarriesOne() {
    assertNull(extractHttpResponse(null, "body", new BasicHttpContext()));
    assertNull(extractHttpResponse(null, null, null));
  }

  /** After a retry, the head from the attempt that completes the exchange is the one reported. */
  @Test
  void theLastResponseHeadWins() {
    TraceContinuedFutureCallback<Object> callback = callback();
    HttpResponse retried = new BasicHttpResponse(200);
    callback.onResponseReceived(new BasicHttpResponse(404));
    callback.onResponseReceived(retried);

    assertSame(retried, callback.receivedResponse());
  }

  /** Heads from a consumer shared by overlapping exchanges can't be told apart, so none counts. */
  @Test
  void overlappingExchangesOnOneConsumerRecordNoHead() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> first = callback();
    TraceContinuedFutureCallback<Object> second = callback();
    first.attachTo(store, consumer);
    second.attachTo(store, consumer);

    store
        .get(consumer)
        .onResponseReceived(new BasicHttpResponse(404)); // as the consumer advice does

    assertSame(TraceContinuedFutureCallback.SHARED_CONSUMER, store.get(consumer));
    assertNull(first.receivedResponse());
    assertNull(second.receivedResponse());
    assertNull(TraceContinuedFutureCallback.SHARED_CONSUMER.receivedResponse());
  }

  @Test
  void detachingReleasesTheConsumer() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> callback = callback();
    callback.attachTo(store, consumer);

    callback.detachFromConsumer();

    assertNull(store.get(consumer));
  }

  @Test
  void detachingLeavesAnotherExchangesAssociation() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> finished = callback();
    finished.attachTo(store, consumer);
    finished.detachFromConsumer();
    TraceContinuedFutureCallback<Object> next = callback();
    next.attachTo(store, consumer);

    finished.detachFromConsumer(); // a second end, e.g. a sync error after a callback

    assertSame(next, store.get(consumer));
  }

  @Test
  void theSharedMarkerIsClearedWhenAnExchangeEnds() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> first = callback();
    first.attachTo(store, consumer);
    callback().attachTo(store, consumer);

    first.detachFromConsumer();

    assertNull(store.get(consumer));
  }

  @Test
  void completingTheExchangeReleasesTheConsumer() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> callback = callback();
    callback.attachTo(store, consumer);

    callback.completed(new BasicHttpResponse(200));

    assertNull(store.get(consumer));
  }

  private static TraceContinuedFutureCallback<Object> callback() {
    return new TraceContinuedFutureCallback<>(
        Context.root().capture(), AgentTracer.noopSpan(), new BasicHttpContext(), null);
  }

  private static AsyncResponseConsumer<?> consumer() {
    return new BasicResponseConsumer<>(new StringAsyncEntityConsumer());
  }

  /** An in-memory stand-in for the agent's context store, keyed by identity like the real one. */
  @SuppressWarnings("rawtypes")
  private static final class MapStore
      implements ContextStore<AsyncResponseConsumer, TraceContinuedFutureCallback> {
    private final Map<AsyncResponseConsumer, TraceContinuedFutureCallback> map =
        new IdentityHashMap<>();

    @Override
    public TraceContinuedFutureCallback get(AsyncResponseConsumer key) {
      return map.get(key);
    }

    @Override
    public void put(AsyncResponseConsumer key, TraceContinuedFutureCallback context) {
      map.put(key, context);
    }

    @Override
    public TraceContinuedFutureCallback getOrPut(
        AsyncResponseConsumer key, TraceContinuedFutureCallback context) {
      return map.computeIfAbsent(key, k -> context);
    }

    @Override
    public TraceContinuedFutureCallback getOrCompute(
        AsyncResponseConsumer key,
        Function<? super AsyncResponseConsumer, TraceContinuedFutureCallback> factory) {
      return map.computeIfAbsent(key, factory);
    }

    @Override
    public TraceContinuedFutureCallback remove(AsyncResponseConsumer key) {
      return map.remove(key);
    }
  }

  private static HttpContext contextWith(HttpResponse response) {
    HttpContext context = new BasicHttpContext();
    context.setAttribute(HttpCoreContext.HTTP_RESPONSE, response);
    return context;
  }
}
