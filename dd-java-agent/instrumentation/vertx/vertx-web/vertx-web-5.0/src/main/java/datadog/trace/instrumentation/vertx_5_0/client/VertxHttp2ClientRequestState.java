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
import datadog.context.ContextContinuation;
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
import javax.annotation.Nullable;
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
  private ContextContinuation pendingParent;
  private boolean started;
  private BlockingException blocked;
  private AgentSpan span;

  private VertxHttp2ClientRequestState(Context parent, boolean grpcOwned) {
    this.parent = parent;
    this.grpcOwned = grpcOwned;
  }

  public static VertxHttp2ClientRequestState captureRequest(boolean grpcOwned) {
    Context context = current();
    Context parent = Context.isCaptureEnabled() && context != root() ? context : null;
    if (parent == null && !grpcOwned) {
      return null;
    }
    VertxHttp2ClientRequestState state = new VertxHttp2ClientRequestState(parent, grpcOwned);
    if (parent != null && !grpcOwned) {
      // Hold the trace through connection acquisition and registration of the client span.
      state.pendingParent = parent.capture();
    }
    return state;
  }

  public Future<HttpClientRequest> rememberRequest(
      Future<HttpClientRequest> future,
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store) {
    try {
      if (future != null && !future.isComplete()) {
        return future.andThen(result -> storeRequest(result.result(), store));
      }
      storeRequest(future == null ? null : future.result(), store);
      return future;
    } catch (Throwable error) {
      releasePendingParent();
      throw error;
    }
  }

  private void storeRequest(
      HttpClientRequest request,
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store) {
    try {
      if (request instanceof HttpClientRequestBase && request.version() == HttpVersion.HTTP_2) {
        // Release the connect continuation even if the request store has no room.
        releaseConnectContinuation(request.connection(), false);
        HttpClientRequestBase key = (HttpClientRequestBase) request;
        boolean hasPendingParent = pendingParent != null;
        // A full weak store can return the new state without saving it.
        if (store.getOrPut(key, this) == this && store.get(key) == this) {
          if (hasPendingParent) {
            // Failure may already have reached the response future before we stored the state.
            request.response().onFailure(this);
          }
          return;
        }
      }
    } catch (Throwable error) {
      LOGGER.debug("Could not store the Vert.x HTTP/2 request context", error);
    }
    releasePendingParent();
  }

  @Nullable
  public static VertxHttp2ClientRequestState stateFor(
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store,
      HttpClientRequestBase request) {
    VertxHttp2ClientRequestState state = store.get(request);
    if (state == null) {
      store.getOrCompute(request, ignored -> new VertxHttp2ClientRequestState(root(), false));
      // Start a span only when response callbacks can retrieve its state.
      state = store.get(request);
      if (state == null) {
        releaseConnectContinuation(request.connection(), false);
      }
    }
    return state;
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
        requestParent = active;
        if (Context.isCaptureEnabled()) {
          parent = active;
        }
      }
      try {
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
        }
      } catch (Throwable error) {
        if (error instanceof BlockingException) {
          blocked = (BlockingException) error;
          parent = null;
        }
        finish(null, error);
        throw error;
      } finally {
        releasePendingParent();
        releaseConnectContinuation(request.connection(), false);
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
    } else {
      releasePendingParent();
    }
  }

  private void releasePendingParent() {
    ContextContinuation continuation;
    synchronized (lock) {
      continuation = pendingParent;
      pendingParent = null;
    }
    if (continuation != null) {
      continuation.release();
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
