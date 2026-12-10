package datadog.trace.instrumentation.vertx_grpcio_client;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameStartsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.grpc.client.GrpcClientCallAdvice;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import io.vertx.core.AsyncResult;
import io.vertx.core.http.RequestOptions;
import io.vertx.grpc.client.GrpcClientRequest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** Traces Vert.x gRPC client calls and propagates their context through the gRPC metadata. */
@AutoService(InstrumenterModule.class)
public final class VertxGrpcIoClientInstrumentation extends InstrumenterModule.Tracing {
  private static final String VERTX_CLIENT_CALL = "io.vertx.grpcio.client.VertxClientCall";
  private static final String CALL_STATE =
      "datadog.trace.instrumentation.vertx_grpcio_client.VertxGrpcClientState";

  public VertxGrpcIoClientInstrumentation() {
    super("vertx-grpcio-client", "vertx", "grpc", "grpc-client");
  }

  @Override
  public boolean isHelperClass(String className) {
    return className.startsWith("datadog.trace.instrumentation.grpc.client.");
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>();
    stores.put(VERTX_CLIENT_CALL, CALL_STATE);
    stores.put("io.grpc.ClientCall", AgentSpan.class.getName());
    stores.put("io.vertx.core.http.RequestOptions", Boolean.class.getName());
    return stores;
  }

  @Override
  public ElementMatcher<? super MethodDescription> methodIgnoreMatcher() {
    return isSynthetic().and(not(requestCompletion()));
  }

  private static ElementMatcher.Junction<MethodDescription> requestCompletion() {
    return nameStartsWith("lambda$start$")
        .and(isSynthetic())
        .and(takesArguments(3))
        .and(takesArgument(0, named("io.grpc.Metadata")))
        .and(takesArgument(1, named("io.grpc.ClientCall$Listener")))
        .and(takesArgument(2, named("io.vertx.core.AsyncResult")));
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return Arrays.asList(
        new ChannelInstrumentation(), new CallInstrumentation(), new RequestInstrumentation());
  }

  static final class RequestInstrumentation
      implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
    @Override
    public String instrumentedType() {
      return "io.vertx.grpc.client.impl.GrpcClientImpl";
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(
          named("request")
              .and(takesArguments(2))
              .and(takesArgument(0, named("io.vertx.core.http.RequestOptions")))
              .and(takesArgument(1, named("io.vertx.grpc.common.ServiceMethod"))),
          VertxGrpcIoClientInstrumentation.class.getName() + "$RequestAdvice");
    }
  }

  public static final class RequestAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(@Advice.Argument(0) RequestOptions options) {
      if (CallDepthThreadLocalMap.getCallDepth(GrpcClientRequest.class) > 0) {
        // These options are created for this gRPC call and passed to the HTTP client.
        InstrumentationContext.get(RequestOptions.class, Boolean.class).put(options, Boolean.TRUE);
      }
    }
  }

  static final class ChannelInstrumentation
      implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
    @Override
    public String instrumentedType() {
      return "io.vertx.grpcio.client.GrpcIoClientChannel";
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(
          named("newCall")
              .and(takesArguments(2))
              .and(takesArgument(0, named("io.grpc.MethodDescriptor")))
              .and(takesArgument(1, named("io.grpc.CallOptions"))),
          VertxGrpcIoClientInstrumentation.class.getName() + "$BridgeAdvice");
    }
  }

  static final class CallInstrumentation
      implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
    @Override
    public String instrumentedType() {
      return VERTX_CLIENT_CALL;
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvices(
          named("start")
              .and(takesArguments(2))
              .and(takesArgument(0, named("io.grpc.ClientCall$Listener")))
              .and(takesArgument(1, named("io.grpc.Metadata"))),
          VertxGrpcIoClientInstrumentation.class.getName() + "$StartAdvice",
          GrpcClientCallAdvice.class.getName() + "$InjectContext");
      transformer.applyAdvice(
          namedOneOf("request", "sendMessage", "halfClose", "cancel").and(isPublic()),
          GrpcClientCallAdvice.class.getName() + "$ActivateSpan");
      // The request future's callback receives the connected request before the response starts.
      transformer.applyAdvice(
          requestCompletion(), VertxGrpcIoClientInstrumentation.class.getName() + "$PeerAdvice");
      transformer.applyAdvice(
          named("doClose")
              .and(takesArguments(2))
              .and(takesArgument(0, named("io.grpc.Status")))
              .and(takesArgument(1, named("io.grpc.Metadata"))),
          VertxGrpcIoClientInstrumentation.class.getName() + "$CloseAdvice");
    }
  }

  public static final class BridgeAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Argument(0) MethodDescriptor<?, ?> method, @Advice.Return ClientCall<?, ?> call) {
      InstrumentationContext.get(VERTX_CLIENT_CALL, CALL_STATE)
          .put(call, new VertxGrpcClientState(method));
    }
  }

  public static final class StartAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static <RespT> ContextScope enter(
        @Advice.This ClientCall<?, ?> call,
        @Advice.Argument(value = 0, readOnly = false) ClientCall.Listener<RespT> listener,
        @Advice.Local("callState") VertxGrpcClientState state) {
      ContextStore<ClientCall<?, ?>, VertxGrpcClientState> calls =
          InstrumentationContext.get(VERTX_CLIENT_CALL, CALL_STATE);
      state = calls.get(call);
      if (state == null) {
        return null;
      }
      VertxGrpcClientListener<RespT> tracingListener = state.start(listener);
      AgentSpan span = tracingListener.span();
      InstrumentationContext.get(ClientCall.class, AgentSpan.class).put(call, span);
      listener = tracingListener;
      ContextScope scope = activateSpan(span);
      CallDepthThreadLocalMap.incrementCallDepth(GrpcClientRequest.class);
      return scope;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.This ClientCall<?, ?> call,
        @Advice.Enter ContextScope scope,
        @Advice.Thrown Throwable error,
        @Advice.Local("callState") VertxGrpcClientState state) {
      if (scope != null) {
        CallDepthThreadLocalMap.decrementCallDepth(GrpcClientRequest.class);
        scope.close();
      }
      if (error != null) {
        InstrumentationContext.get(VERTX_CLIENT_CALL, CALL_STATE).remove(call);
        InstrumentationContext.get(ClientCall.class, AgentSpan.class).remove(call);
        if (state != null) {
          state.finishOnError(error);
        }
      }
    }
  }

  public static final class PeerAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(
        @Advice.This ClientCall<?, ?> call,
        @Advice.Argument(2) AsyncResult<GrpcClientRequest<?, ?>> result) {
      if (result.succeeded()) {
        ContextStore<ClientCall<?, ?>, VertxGrpcClientState> calls =
            InstrumentationContext.get(VERTX_CLIENT_CALL, CALL_STATE);
        VertxGrpcClientState state = calls.get(call);
        if (state != null) {
          VertxGrpcClientListener<?> listener = state.listener();
          if (listener != null) {
            listener.capturePeer(result.result());
          }
        }
      }
    }
  }

  public static final class CloseAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.This ClientCall<?, ?> call, @Advice.Thrown Throwable error) {
      ContextStore<ClientCall<?, ?>, VertxGrpcClientState> calls =
          InstrumentationContext.get(VERTX_CLIENT_CALL, CALL_STATE);
      VertxGrpcClientState state = calls.remove(call);
      InstrumentationContext.get(ClientCall.class, AgentSpan.class).remove(call);
      // An executor can reject the close callback before the listener sees the terminal status.
      if (error != null && state != null) {
        state.finishOnError(error);
      }
    }
  }
}
