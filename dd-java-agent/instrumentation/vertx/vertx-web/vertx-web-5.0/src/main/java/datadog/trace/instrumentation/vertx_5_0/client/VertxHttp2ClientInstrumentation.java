package datadog.trace.instrumentation.vertx_5_0.client;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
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
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.instrumentation.vertx_5_0.server.VertxVersionMatcher;
import io.vertx.core.Future;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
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
  private static final String REQUEST = "io.vertx.core.http.impl.HttpClientRequestImpl";
  private static final String REQUEST_BASE = "io.vertx.core.http.impl.HttpClientRequestBase";
  private static final String RESPONSE = "io.vertx.core.http.impl.HttpClientResponseImpl";

  public VertxHttp2ClientInstrumentation() {
    super("vertx", "vertx-5.0");
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {CLIENT, REQUEST, REQUEST_BASE, RESPONSE};
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    return new Reference[] {VertxVersionMatcher.HTTP_HEADERS_INTERNAL};
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      packageName + ".VertxHttp2ClientDecorator",
      packageName + ".VertxHttp2ClientRequestState",
      "datadog.trace.instrumentation.netty41.AttributeKeys"
    };
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(REQUEST_BASE, packageName + ".VertxHttp2ClientRequestState");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String advice = getClass().getName() + "$";
    transformer.applyAdvice(
        isDeclaredBy(named(CLIENT))
            .and(named("request"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("io.vertx.core.http.RequestOptions"))),
        advice + "AcquireRequest");
    transformer.applyAdvice(
        isDeclaredBy(named(REQUEST)).and(named("doWrite")).and(takesArguments(3)),
        advice + "WriteRequest");
    transformer.applyAdvice(
        isDeclaredBy(named(REQUEST_BASE)).and(named("handleResponse")).and(takesArguments(1)),
        advice + "ReceiveHeaders");
    transformer.applyAdvice(
        isDeclaredBy(named(REQUEST_BASE)).and(named("fail")).and(takesArguments(1)),
        advice + "FailRequest");
    transformer.applyAdvice(
        isDeclaredBy(named(REQUEST))
            .and(namedOneOf("handleException", "handleContinue", "handleEarlyHints")),
        advice + "RequestCallback");
    transformer.applyAdvice(
        isDeclaredBy(named(RESPONSE))
            .and(namedOneOf("handleChunk", "handleEnd", "handleTrailers", "handleException")),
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
                InstrumentationContext.get(
                    HttpClientRequestBase.class, VertxHttp2ClientRequestState.class));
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
          InstrumentationContext.get(
              HttpClientRequestBase.class, VertxHttp2ClientRequestState.class);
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

  public static class ReceiveHeaders {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.This HttpClientRequestBase request,
        @Advice.Argument(0) HttpClientResponse response) {
      VertxHttp2ClientRequestState state =
          InstrumentationContext.get(
                  HttpClientRequestBase.class, VertxHttp2ClientRequestState.class)
              .get(request);
      if (state == null) {
        return null;
      }
      state.finish(response, null);
      return state.attachParent();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }

  public static class FailRequest {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.This HttpClientRequestBase request, @Advice.Argument(0) Throwable error) {
      VertxHttp2ClientRequestState state =
          InstrumentationContext.get(
                  HttpClientRequestBase.class, VertxHttp2ClientRequestState.class)
              .get(request);
      if (state == null) {
        return null;
      }
      state.handle(error);
      return state.attachParent();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }

  public static class RequestCallback {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(@Advice.This HttpClientRequestBase request) {
      VertxHttp2ClientRequestState state =
          InstrumentationContext.get(
                  HttpClientRequestBase.class, VertxHttp2ClientRequestState.class)
              .get(request);
      return state == null ? null : state.attachParent();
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
    public static ContextScope enter(@Advice.FieldValue("request") HttpClientRequestBase request) {
      VertxHttp2ClientRequestState state =
          InstrumentationContext.get(
                  HttpClientRequestBase.class, VertxHttp2ClientRequestState.class)
              .get(request);
      return state == null ? null : state.attachParent();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }
}
