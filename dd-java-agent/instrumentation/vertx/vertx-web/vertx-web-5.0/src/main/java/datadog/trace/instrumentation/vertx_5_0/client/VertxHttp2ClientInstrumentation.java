package datadog.trace.instrumentation.vertx_5_0.client;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.InstrumentationContext.get;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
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
import datadog.trace.instrumentation.vertx_5_0.server.VertxVersionMatcher;
import io.netty.channel.Channel;
import io.vertx.core.Future;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.impl.HttpClientRequestBase;
import io.vertx.core.http.impl.HttpClientStream;
import io.vertx.core.net.impl.ConnectionBase;
import java.util.HashMap;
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
  private static final String UPGRADING_STREAM =
      "io.vertx.core.http.impl.Http2UpgradeClientConnection$UpgradingStream";
  private static final String TCP_UPGRADING_STREAM =
      "io.vertx.core.http.impl.tcp.Http2UpgradeClientConnection$UpgradingStream";
  private static final String STATISTICS_STREAM =
      "io.vertx.core.http.impl.StatisticsGatheringHttpClientStream";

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
      UPGRADING_STREAM,
      TCP_UPGRADING_STREAM,
      STATISTICS_STREAM
    };
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    return new Reference[] {VertxVersionMatcher.HTTP_HEADERS_INTERNAL};
  }

  @Override
  public boolean isHelperClass(String name) {
    return name.equals("datadog.trace.instrumentation.netty41.AttributeKeys")
        || name.equals("datadog.trace.instrumentation.netty41.ConnectContinuationCleanup");
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>();
    stores.put(REQUEST_BASE, packageName + ".VertxHttp2ClientRequestState");
    stores.put("io.vertx.core.http.impl.HttpClientStream", "io.netty.channel.Channel");
    stores.put("io.vertx.core.http.RequestOptions", Boolean.class.getName());
    return stores;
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
        isConstructor().and(isDeclaredBy(namedOneOf(UPGRADING_STREAM, TCP_UPGRADING_STREAM))),
        advice + "UpgradingStream");
    transformer.applyAdvice(
        isConstructor().and(isDeclaredBy(named(STATISTICS_STREAM))), advice + "StatisticsStream");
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
        @Advice.Argument(0) RequestOptions options,
        @Advice.Enter Context parent,
        @Advice.Return(readOnly = false) Future<HttpClientRequest> result) {
      boolean grpcOwned = get(RequestOptions.class, Boolean.class).get(options) == Boolean.TRUE;
      if (parent != null || grpcOwned) {
        result =
            VertxHttp2ClientRequestState.rememberParent(
                result,
                parent,
                grpcOwned,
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

  public static class UpgradingStream {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This HttpClientStream stream,
        @Advice.FieldValue("upgradingConnection") ConnectionBase connection) {
      get(HttpClientStream.class, Channel.class).put(stream, connection.channel());
    }
  }

  public static class StatisticsStream {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This HttpClientStream stream,
        @Advice.FieldValue("delegate") HttpClientStream delegate) {
      ContextStore<HttpClientStream, Channel> channels = get(HttpClientStream.class, Channel.class);
      // Vert.x wraps the stream when client metrics are enabled.
      Channel channel = channels.get(delegate);
      if (channel != null) {
        channels.put(stream, channel);
      }
    }
  }

  public static class WriteRequest {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static VertxHttp2ClientRequestState enter(
        @Advice.This HttpClientRequestBase request,
        @Advice.FieldValue("stream") HttpClientStream stream) {
      if (request.version() != HttpVersion.HTTP_2
          || get(HttpClientStream.class, Channel.class).get(stream) != null) {
        // Netty already traced the write on an upgrading stream.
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
        @Advice.FieldValue("stream") HttpClientStream stream,
        @Advice.Argument(value = 0, optional = true) Object event,
        @Advice.Argument(value = 1, optional = true) HttpClientResponse response) {
      ContextStore<HttpClientRequestBase, VertxHttp2ClientRequestState> store =
          get(HttpClientRequestBase.class, VertxHttp2ClientRequestState.class);
      VertxHttp2ClientRequestState state = store.get(request);
      if (state == null) {
        Channel channel = get(HttpClientStream.class, Channel.class).get(stream);
        if (channel != null && request.version() == HttpVersion.HTTP_2) {
          state = VertxHttp2ClientRequestState.takeUpgradeSpan(channel);
          if (state != null) {
            store.put(request, state);
          }
        }
      }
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
