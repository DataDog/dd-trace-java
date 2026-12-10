package datadog.trace.instrumentation.vertx_5_0.client;

import static datadog.context.Context.current;
import static datadog.context.Context.root;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.vertx_5_0.client.VertxHttp2ClientDecorator.DECORATE;
import static datadog.trace.instrumentation.vertx_5_0.client.VertxHttp2ClientDecorator.OPERATION_NAME;

import datadog.appsec.api.blocking.BlockingException;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.context.propagation.CarrierSetter;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.netty41.ConnectContinuationCleanup;
import io.netty.channel.Channel;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.util.Attribute;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.impl.HttpClientRequestBase;
import io.vertx.core.net.impl.ConnectionBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Stores the current exchange on the individual request so HTTP/2 streams remain independent. */
public final class VertxHttp2ClientRequestState implements Handler<Throwable> {
  private static final Logger LOGGER = LoggerFactory.getLogger(VertxHttp2ClientRequestState.class);
  private static final CarrierSetter<MultiMap> SETTER = MultiMap::set;
  private static final boolean AWS_LEGACY_TRACING = Config.get().isAwsLegacyTracingEnabled();

  private final Object lock = new Object();
  private final boolean grpcOwned;
  private volatile Context parent;
  private boolean started;
  private BlockingException blocked;
  private AgentSpan span;

  private VertxHttp2ClientRequestState(Context parent, boolean grpcOwned) {
    this.parent = parent;
    this.grpcOwned = grpcOwned;
  }

  public static Context captureParent() {
    Context context = current();
    return Context.isCaptureEnabled() && context != root() ? context : null;
  }

  public static Future<HttpClientRequest> rememberParent(
      Future<HttpClientRequest> future,
      Context parent,
      boolean grpcOwned,
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store) {
    if (future.isComplete()) {
      if (future.succeeded()) {
        rememberParent(future.result(), parent, grpcOwned, store);
      }
      return future;
    }
    // Connection acquisition may complete without the context active at request().
    return future.map(request -> {
      try {
        rememberParent(request, parent, grpcOwned, store);
      } catch (Throwable error) {
        LOGGER.debug("Could not store the Vert.x HTTP/2 request context", error);
      }
      return request;
    });
  }

  private static void rememberParent(
      HttpClientRequest request,
      Context parent,
      boolean grpcOwned,
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store) {
    if (request.version() == HttpVersion.HTTP_2 && request instanceof HttpClientRequestBase) {
      store.put(
          (HttpClientRequestBase) request, new VertxHttp2ClientRequestState(parent, grpcOwned));
      releaseConnectContinuation(request.connection(), false);
    }
  }

  public static VertxHttp2ClientRequestState stateFor(
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store,
      HttpClientRequestBase request) {
    return store.getOrCompute(request, ignored -> new VertxHttp2ClientRequestState(root(), false));
  }

  public static VertxHttp2ClientRequestState takeUpgradeSpan(Channel channel) {
    if (!channel.hasAttr(CONTEXT_ATTRIBUTE_KEY)) {
      return null;
    }
    // Netty traces the HTTP/1.1 write, but Vert.x delivers the response on HTTP/2 stream 1.
    Attribute<Context> contextAttr = channel.attr(CONTEXT_ATTRIBUTE_KEY);
    Context context = contextAttr.get();
    AgentSpan span = AgentSpan.fromContext(context);
    Attribute<AgentSpan> parentAttr = channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY);
    AgentSpan parent = parentAttr.get();
    // Claim the span once so channel close cannot also finish it.
    if (span == null || span == parent || !contextAttr.compareAndSet(context, null)) {
      return null;
    }
    parentAttr.compareAndSet(parent, null);
    VertxHttp2ClientRequestState state =
        new VertxHttp2ClientRequestState(context.with(parent == null ? noopSpan() : parent), false);
    state.started = true;
    state.span = span;
    return state;
  }

  public boolean start(HttpClientRequestBase request) {
    synchronized (lock) {
      if (blocked != null) {
        throw blocked;
      }
      Context requestParent = parent;
      if (started || requestParent == null || request.response().isComplete()) {
        return false;
      }
      started = true;
      Context active = current();
      if (active != root() && active != noopSpan()) {
        requestParent = parent = active;
      }
      releaseConnectContinuation(request.connection(), false);
      if (grpcOwned) {
        // gRPC owns the client span and propagation. Retain the parent for response callbacks.
        return false;
      }
      MultiMap headers = request.headers();
      boolean awsRequest = headers.contains("amz-sdk-invocation-id");
      if (DECORATE.isAgentRequest(request) || (awsRequest && !AWS_LEGACY_TRACING)) {
        return false;
      }
      try (ContextScope ignored = requestParent.attach()) {
        span = startSpan("vertx", OPERATION_NAME);
        DECORATE.afterStart(span);
        DECORATE.onRequest(span, request);
        if (!awsRequest) {
          DECORATE.injectContext(requestParent.with(span), headers, SETTER);
        }
        return true;
      } catch (Throwable error) {
        if (error instanceof BlockingException) {
          blocked = (BlockingException) error;
          parent = null;
        }
        finish(null, error);
        throw error;
      }
    }
  }

  public ContextScope dispatch(Object event, HttpClientResponse response) {
    Throwable error = event instanceof Throwable ? (Throwable) event : null;
    ContextScope scope = attachParent(error != null);
    try {
      if (response != null || error != null) {
        finish(response, error);
      }
      return scope;
    } catch (Throwable failure) {
      if (scope != null) {
        scope.close();
      }
      throw failure;
    }
  }

  public ContextScope attachParent(boolean terminal) {
    Context context = parent;
    if (terminal) {
      // Keep the parent active for delivery without retaining it on the completed response.
      synchronized (lock) {
        context = parent;
        parent = null;
      }
    }
    return context == null || context == current() ? null : context.attach();
  }

  @Override
  public void handle(Throwable error) {
    finish(null, error);
  }

  private void finish(HttpClientResponse response, Throwable error) {
    AgentSpan completed;
    synchronized (lock) {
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

  public static void releaseConnectContinuation(HttpConnection connection, boolean checkProtocol) {
    if (connection instanceof ConnectionBase) {
      Channel channel = ((ConnectionBase) connection).channel();
      if (!checkProtocol
          || (channel.hasAttr(CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)
              && channel.pipeline().get(Http2ConnectionHandler.class) != null)) {
        ConnectContinuationCleanup.cancel(channel);
      }
    }
  }
}
