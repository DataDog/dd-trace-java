package datadog.trace.instrumentation.vertx_5_0.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.vertx_5_0.client.VertxHttp2ClientDecorator.DECORATE;
import static datadog.trace.instrumentation.vertx_5_0.client.VertxHttp2ClientDecorator.OPERATION_NAME;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.context.propagation.CarrierSetter;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.netty.channel.Channel;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.impl.HttpClientRequestBase;
import io.vertx.core.net.impl.ConnectionBase;

/** Stores the current exchange on the individual request so HTTP/2 streams remain independent. */
public final class VertxHttp2ClientRequestState implements Handler<Throwable> {
  private static final CarrierSetter<MultiMap> SETTER = MultiMap::set;
  private static final boolean AWS_LEGACY_TRACING = Config.get().isAwsLegacyTracingEnabled();

  private volatile Context parent;
  private boolean started;
  private AgentSpan span;

  private VertxHttp2ClientRequestState(Context parent) {
    this.parent = parent;
  }

  public static Context captureParent() {
    Context context = Context.current();
    return Context.isCaptureEnabled() && context != Context.root() ? context : null;
  }

  public static Future<HttpClientRequest> rememberParent(
      Future<HttpClientRequest> future,
      Context parent,
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store) {
    // Connection acquisition may complete without the context active at request().
    return future.map(request -> {
      if (request.version() == HttpVersion.HTTP_2 && request instanceof HttpClientRequestBase) {
        store.put((HttpClientRequestBase) request, new VertxHttp2ClientRequestState(parent));
        // A native HTTP/2 stream bypasses the Netty HTTP handler that consumes this continuation.
        releaseConnectContinuation(request);
      }
      return request;
    });
  }

  public static VertxHttp2ClientRequestState stateFor(
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store,
      HttpClientRequestBase request) {
    return store.getOrCompute(request, ignored -> new VertxHttp2ClientRequestState(Context.root()));
  }

  public synchronized boolean start(HttpClientRequestBase request) {
    if (started || request.response().isComplete()) {
      return false;
    }
    started = true;
    Context current = Context.current();
    if (current != Context.root() && current != noopSpan()) {
      parent = current;
    }
    releaseConnectContinuation(request);
    boolean awsRequest = request.headers().contains("amz-sdk-invocation-id");
    if (DECORATE.isAgentRequest(request) || (awsRequest && !AWS_LEGACY_TRACING)) {
      return false;
    }
    try (ContextScope ignored = parent.attach()) {
      span = startSpan("vertx", OPERATION_NAME);
      DECORATE.afterStart(span);
      DECORATE.onRequest(span, request);
      if (!awsRequest) {
        DECORATE.injectContext(parent.with(span), request.headers(), SETTER);
      }
      return true;
    } catch (Throwable error) {
      finish(null, error);
      throw error;
    }
  }

  public ContextScope attachParent() {
    Context context = parent;
    return context == Context.current() ? null : context.attach();
  }

  @Override
  public void handle(Throwable error) {
    finish(null, error);
  }

  public void finish(HttpClientResponse response, Throwable error) {
    AgentSpan completed;
    synchronized (this) {
      completed = span;
      span = null;
    }
    if (completed != null) {
      try {
        if (error != null) {
          DECORATE.onError(completed, error);
        }
        DECORATE.onResponse(completed, response);
        DECORATE.beforeFinish(completed);
      } finally {
        completed.finish();
      }
    }
  }

  private static void releaseConnectContinuation(HttpClientRequest request) {
    HttpConnection connection = request.connection();
    if (connection instanceof ConnectionBase) {
      Channel channel = ((ConnectionBase) connection).channel();
      if (channel.hasAttr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)) {
        ContextContinuation continuation =
            channel.attr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY).getAndRemove();
        if (continuation != null) {
          continuation.release();
        }
      }
    }
  }
}
