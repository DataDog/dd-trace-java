package client;

import static datadog.trace.api.config.TraceInstrumentationConfig.RUNTIME_CONTEXT_FIELD_INJECTION;
import static datadog.trace.api.config.TraceInstrumentationConfig.RUNTIME_CONTEXT_MAP_PER_STORE;
import static datadog.trace.bootstrap.FieldBackedContextStores.getContextStore;
import static datadog.trace.bootstrap.FieldBackedContextStores.getContextStoreId;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.context.ContextScope;
import datadog.instrument.fieldinject.KeyWithValue;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.core.DDSpan;
import datadog.trace.instrumentation.vertx_5_0.client.VertxHttp2ClientRequestState;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.impl.HttpClientRequestBase;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@WithConfig(key = RUNTIME_CONTEXT_FIELD_INJECTION, value = "false")
@WithConfig(key = RUNTIME_CONTEXT_MAP_PER_STORE, value = "true")
class VertxHttp2FallbackStoreForkedTest extends AbstractVertxHttpClientTracingTest {
  private static final int FALLBACK_STORE_CAPACITY = 50_000;
  // Keep the keys reachable until the request has completed.
  private final Object[] keys = new Object[FALLBACK_STORE_CAPACITY];
  private int storeId;
  private HttpClient client;

  @BeforeEach
  void fillFallbackStore() throws Exception {
    storeId =
        getContextStoreId(
            HttpClientRequestBase.class.getName(), VertxHttp2ClientRequestState.class.getName());
    ContextStore<Object, Object> store = getContextStore(storeId);
    for (int i = 0; i < keys.length; i++) {
      Object key = new Object();
      keys[i] = key;
      store.put(key, Boolean.TRUE);
    }
    Object overflow = new Object();
    store.put(overflow, Boolean.TRUE);
    assertNull(store.remove(overflow), "The fallback store must reject new entries");

    startServer(
        new HttpServerOptions(), VertxHttp2FallbackStoreForkedTest::respondWithTraceHeaders);
    client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false));
  }

  @AfterEach
  void emptyFallbackStore() {
    ContextStore<Object, Object> store = getContextStore(storeId);
    for (Object key : keys) {
      if (key != null) {
        store.remove(key);
      }
    }
  }

  @Test
  void releasesTheAcquisitionParentWhenTheFallbackStoreIsFull() throws Exception {
    DDSpan parent = (DDSpan) startSpan("test", "acquire");
    Future<HttpClientRequest> acquiring;
    try (ContextScope ignored = activateSpan(parent)) {
      acquiring = client.request(requestOptions("/acquire"));
    } finally {
      parent.finish();
    }

    HttpClientRequest request = await(acquiring);
    assertUsesFallbackStore(request);
    awaitResponseBody(request.send());
    writer.waitUntilReported(parent, TRACE_REPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  @Test
  void skipsTracingTheWriteWhenTheFallbackStoreIsFull() throws Exception {
    HttpClientRequest request = await(client.request(requestOptions("/write")));
    assertUsesFallbackStore(request);

    DDSpan parent = (DDSpan) startSpan("test", "write");
    Future<HttpClientResponse> sending;
    try (ContextScope ignored = activateSpan(parent)) {
      sending = request.send();
    } finally {
      parent.finish();
    }

    assertEquals("null/null", awaitResponseBody(sending), "Trace headers received by the server");
    writer.waitUntilReported(parent, TRACE_REPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  private void assertUsesFallbackStore(HttpClientRequest request) {
    assertFalse(request instanceof KeyWithValue, "Context field injection must be disabled");
    assertNull(
        getContextStore(storeId).get(request), "The full fallback store cannot hold request state");
  }

  private static String awaitResponseBody(Future<HttpClientResponse> sending) throws Exception {
    return await(
        sending
            .compose(response -> {
              assertEquals(HttpVersion.HTTP_2, response.version());
              assertEquals(200, response.statusCode());
              return response.body();
            })
            .map(Buffer::toString));
  }
}
