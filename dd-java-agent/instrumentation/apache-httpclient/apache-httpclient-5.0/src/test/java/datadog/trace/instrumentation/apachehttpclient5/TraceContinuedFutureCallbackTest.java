package datadog.trace.instrumentation.apachehttpclient5;

import static datadog.trace.instrumentation.apachehttpclient5.TraceContinuedFutureCallback.extractHttpResponse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
  void aRetrysHeadReplacesTheFailedAttempts() {
    TraceContinuedFutureCallback<Object> callback = callback();
    consume(callback, new BasicHttpResponse(404));
    consume(callback, new BasicHttpResponse(200));

    assertEquals(200, callback.receivedResponse().getCode());
  }

  /** A consumer passing a replacement head to super leaves the server's head in place. */
  @Test
  void aNestedCallKeepsTheServersHead() {
    TraceContinuedFutureCallback<Object> callback = callback();
    assertTrue(callback.beginConsume(new BasicHttpResponse(404)));
    assertFalse(callback.beginConsume(new BasicHttpResponse(200))); // the nested super call
    callback.endConsume();

    assertEquals(404, callback.receivedResponse().getCode());
  }

  /** A consumer that rewrites the head it received, in buildResult, doesn't change the span's. */
  @Test
  void theSnapshotIgnoresLaterChangesToTheHead() {
    TraceContinuedFutureCallback<Object> callback = callback();
    HttpResponse head = new BasicHttpResponse(404);
    head.setHeader("X-Request-Id", "server");
    consume(callback, head);

    head.setCode(200);
    head.setHeader("X-Request-Id", "rewritten");

    assertEquals(404, callback.receivedResponse().getCode());
    assertEquals("server", callback.receivedResponse().getFirstHeader("X-Request-Id").getValue());
  }

  @Test
  void theSnapshotIsClearedWhenTheExchangeEnds() {
    TraceContinuedFutureCallback<Object> callback = callback();
    consume(callback, new BasicHttpResponse(404));

    callback.completed("body");
    consume(callback, new BasicHttpResponse(500)); // a late delivery

    assertNull(callback.receivedResponse());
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

    consumeVia(store, consumer, new BasicHttpResponse(404)); // as the consumer advice does

    assertSame(TraceContinuedFutureCallback.REUSED_CONSUMER, store.get(consumer));
    assertNull(first.receivedResponse());
    assertNull(second.receivedResponse());
  }

  /**
   * A consumer stays marked after the first exchange ends, so a late head can't reach a new one.
   */
  @Test
  void aConsumerReusedAfterItsExchangeEndsRecordsNoHead() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> first = callback();
    first.attachTo(store, consumer);
    first.cancelled();
    TraceContinuedFutureCallback<Object> next = callback();
    next.attachTo(store, consumer);

    consumeVia(store, consumer, new BasicHttpResponse(404)); // e.g. the cancelled one's late head

    assertSame(TraceContinuedFutureCallback.REUSED_CONSUMER, store.get(consumer));
    assertNull(next.receivedResponse());
  }

  @Test
  void endingTheExchangeRetiresTheConsumer() {
    MapStore store = new MapStore();
    AsyncResponseConsumer<?> consumer = consumer();
    TraceContinuedFutureCallback<Object> callback = callback();
    callback.attachTo(store, consumer);

    callback.completed(new BasicHttpResponse(200));

    assertSame(TraceContinuedFutureCallback.REUSED_CONSUMER, store.get(consumer));
  }

  /**
   * The marker a retired consumer keeps must not be an instance of a class the application's loader
   * defines (the helper is injected there), or the weak-map fallback would pin that loader.
   */
  @Test
  void theReuseMarkerIsABootstrapClass() {
    assertNull(TraceContinuedFutureCallback.REUSED_CONSUMER.getClass().getClassLoader());
  }

  /** As the consumer advice does, through the store's value for the consumer. */
  private static void consumeVia(
      MapStore store, AsyncResponseConsumer<?> consumer, HttpResponse head) {
    TraceContinuedFutureCallback<?> callback =
        TraceContinuedFutureCallback.beginConsume(store.get(consumer), head);
    if (callback != null) {
      callback.endConsume();
    }
  }

  /** As the consumer advice does: record on entry, and end the call on exit. */
  private static void consume(TraceContinuedFutureCallback<?> callback, HttpResponse head) {
    if (callback.beginConsume(head)) {
      callback.endConsume();
    }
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
  private static final class MapStore implements ContextStore<AsyncResponseConsumer, Object> {
    private final Map<AsyncResponseConsumer, Object> map = new IdentityHashMap<>();

    @Override
    public Object get(AsyncResponseConsumer key) {
      return map.get(key);
    }

    @Override
    public void put(AsyncResponseConsumer key, Object context) {
      map.put(key, context);
    }

    @Override
    public Object getOrPut(AsyncResponseConsumer key, Object context) {
      return map.computeIfAbsent(key, k -> context);
    }

    @Override
    public Object getOrCompute(
        AsyncResponseConsumer key, Function<? super AsyncResponseConsumer, Object> factory) {
      return map.computeIfAbsent(key, factory);
    }

    @Override
    public Object remove(AsyncResponseConsumer key) {
      return map.remove(key);
    }
  }

  private static HttpContext contextWith(HttpResponse response) {
    HttpContext context = new BasicHttpContext();
    context.setAttribute(HttpCoreContext.HTTP_RESPONSE, response);
    return context;
  }
}
