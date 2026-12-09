package datadog.trace.instrumentation.vertx_5_0.client;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.InstrumentationContext.get;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.instrumentation.netty41.Http2ConnectContinuationListener;
import datadog.trace.instrumentation.vertx_5_0.server.VertxVersionMatcher;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.vertx.core.Future;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.impl.HttpClientRequestBase;
import java.util.Collections;
import java.util.Map;
import net.bytebuddy.asm.Advice;

/** Traces HTTP/2 requests sent through the Vert.x client streams. */
@AutoService(InstrumenterModule.class)
public final class VertxHttp2ClientInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {
  private static final String CLIENT = "io.vertx.core.http.impl.HttpClientImpl";
  private static final String UNPOOLED_CONNECTION =
      "io.vertx.core.http.impl.UnpooledHttpClientConnection";
  private static final String REQUEST = "io.vertx.core.http.impl.HttpClientRequestImpl";
  private static final String REQUEST_BASE = "io.vertx.core.http.impl.HttpClientRequestBase";
  private static final String RESPONSE = "io.vertx.core.http.impl.HttpClientResponseImpl";

  public VertxHttp2ClientInstrumentation() {
    super("vertx", "vertx-5.0");
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      CLIENT,
      UNPOOLED_CONNECTION,
      REQUEST,
      REQUEST_BASE,
      RESPONSE,
      "io.vertx.core.http.impl.VertxHttp2ConnectionHandler",
      "io.vertx.core.http.impl.http2.codec.VertxHttp2ConnectionHandler"
    };
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    return new Reference[] {VertxVersionMatcher.HTTP_HEADERS_INTERNAL};
  }

  @Override
  public boolean isHelperClass(String name) {
    return name.equals("datadog.trace.instrumentation.netty41.AttributeKeys")
        || name.equals("datadog.trace.instrumentation.netty41.Http2ConnectContinuationListener");
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(REQUEST_BASE, packageName + ".VertxHttp2ClientRequestState");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String advice = getClass().getName() + "$";
    transformer.applyAdvice(
        isDeclaredBy(namedOneOf(CLIENT, UNPOOLED_CONNECTION))
            .and(named("request"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("io.vertx.core.http.RequestOptions"))),
        advice + "AcquireRequest");
    transformer.applyAdvice(
        isDeclaredBy(named(UNPOOLED_CONNECTION)).and(named("init")).and(takesArguments(0)),
        advice + "UnpooledConnection");
    transformer.applyAdvice(
        named("channelInactive")
            .and(takesArguments(1))
            .and(takesArgument(0, named("io.netty.channel.ChannelHandlerContext"))),
        advice + "Http2ConnectionClosed");
    transformer.applyAdvice(
        isDeclaredBy(named(REQUEST)).and(named("doWrite")).and(takesArguments(3)),
        advice + "WriteRequest");
    transformer.applyAdvice(
        isDeclaredBy(named(REQUEST_BASE))
            .and(named("fail"))
            .and(takesArguments(1))
            .or(
                isDeclaredBy(named(REQUEST))
                    .and(
                        named("handleResponse")
                            .and(takesArguments(3))
                            .or(
                                namedOneOf(
                                    "handleException", "handleContinue", "handleEarlyHints")))),
        advice + "RequestCallback");
    transformer.applyAdvice(
        isDeclaredBy(named(RESPONSE))
            .and(
                namedOneOf(
                    "handleChunk",
                    "handleEnd",
                    "handleTrailers",
                    "handleException",
                    "handleUnknownFrame",
                    "handlePriorityChange")),
        advice + "ResponseCallback");
  }

  public static class AcquireRequest {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Context enter() {
      return VertxHttp2ClientRequestState.captureParent();
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Enter Context parent,
        @Advice.Return(readOnly = false) Future<HttpClientRequest> result) {
      if (parent != null) {
        result =
            VertxHttp2ClientRequestState.rememberParent(
                result,
                parent,
                get(HttpClientRequestBase.class, VertxHttp2ClientRequestState.class));
      }
    }
  }

  public static class UnpooledConnection {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(@Advice.FieldValue("actual") HttpConnection connection) {
      VertxHttp2ClientRequestState.releaseConnectContinuation(connection, true);
    }
  }

  public static class Http2ConnectionClosed {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(
        @Advice.This Http2ConnectionHandler handler,
        @Advice.Argument(0) ChannelHandlerContext ctx) {
      if (!handler.connection().isServer()) {
        // The connection can close before Vert.x hands a request back to the caller.
        Http2ConnectContinuationListener.cancel(ctx.channel());
      }
    }
  }

  public static class WriteRequest {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static VertxHttp2ClientRequestState enter(@Advice.This HttpClientRequestBase request) {
      if (request.version() != HttpVersion.HTTP_2) {
        return null;
      }
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store =
          get(HttpClientRequestBase.class, VertxHttp2ClientRequestState.class);
      VertxHttp2ClientRequestState state = VertxHttp2ClientRequestState.stateFor(store, request);
      return state.start(request) ? state : null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter VertxHttp2ClientRequestState state,
        @Advice.Return Future<Void> write,
        @Advice.Thrown Throwable error) {
      if (state != null) {
        if (error != null) {
          state.handle(error);
        } else {
          write.onFailure(state);
        }
      }
    }
  }

  public static class RequestCallback {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.This HttpClientRequestBase request,
        @Advice.Argument(value = 0, optional = true) Object event,
        @Advice.Argument(value = 1, optional = true) HttpClientResponse response) {
      VertxHttp2ClientRequestState state =
          get(HttpClientRequestBase.class, VertxHttp2ClientRequestState.class).get(request);
      return state == null ? null : state.dispatch(event, response);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }

  public static class ResponseCallback {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.FieldValue("request") HttpClientRequestBase request,
        @Advice.Origin("#m") String method) {
      VertxHttp2ClientRequestState state =
          get(HttpClientRequestBase.class, VertxHttp2ClientRequestState.class).get(request);
      return state == null
          ? null
          : state.attachParent("handleEnd".equals(method) || "handleException".equals(method));
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }
}
