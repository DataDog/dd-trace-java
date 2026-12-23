package datadog.trace.instrumentation.armeria.grpc.server;

import static datadog.context.Context.root;
import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.api.datastreams.DataStreamsContext.forGrpcServer;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.bootstrap.instrumentation.api.AgentSpan.fromContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.armeria.grpc.server.GrpcExtractAdapter.GETTER;
import static datadog.trace.instrumentation.armeria.grpc.server.GrpcServerDecorator.DECORATE;
import static datadog.trace.instrumentation.armeria.grpc.server.GrpcServerDecorator.GRPC_MESSAGE;
import static datadog.trace.instrumentation.armeria.grpc.server.GrpcServerDecorator.GRPC_SERVER;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.appsec.AppSecContext;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.function.TriConsumer;
import datadog.trace.api.function.TriFunction;
import datadog.trace.api.gateway.CallbackProvider;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.IGSpanInfo;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.annotation.Nonnull;

public class TracingServerInterceptor implements ServerInterceptor {
  private static final Function<String, Metadata.Key<String>> KEY_MAKER =
      key -> Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER);
  private static final DDCache<String, Metadata.Key<String>> KEY_CACHE =
      DDCaches.newFixedSizeCache(64);

  public static final TracingServerInterceptor INSTANCE = new TracingServerInterceptor();
  private static final Set<String> IGNORED_METHODS = Config.get().getGrpcIgnoredInboundMethods();

  private TracingServerInterceptor() {}

  protected static AgentTracer.TracerAPI tracer() {
    return AgentTracer.get();
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      final ServerCall<ReqT, RespT> call,
      final Metadata headers,
      final ServerCallHandler<ReqT, RespT> next) {
    if (IGNORED_METHODS.contains(call.getMethodDescriptor().getFullMethodName())) {
      return next.startCall(call, headers);
    }

    // Extract the full context so non-span elements (e.g. W3C baggage) stay current with the span
    Context parentContext = defaultPropagator().extract(root(), headers, GETTER);
    AgentTracer.TracerAPI tracer = tracer();
    AgentSpanContext spanContext = callIGCallbackRequestStarted(tracer, parentContext);

    CallbackProvider cbp = tracer.getCallbackProvider(RequestContextSlot.APPSEC);
    final AgentSpan span =
        startSpan(DECORATE.instrumentationNames()[0], GRPC_SERVER, spanContext).setMeasured(true);

    AgentTracer.get().getDataStreamsMonitoring().setCheckpoint(span, forGrpcServer());

    RequestContext reqContext = span.getRequestContext();
    if (reqContext != null) {
      callIGCallbackClientAddress(cbp, reqContext, call);
      callIGCallbackHeaders(cbp, reqContext, headers);
      callIGCallbackGrpcServerMethod(cbp, reqContext, call.getMethodDescriptor());
    }

    DECORATE.afterStart(span);
    DECORATE.onCall(span, call);

    final Context context = parentContext.with(span);
    final ServerCall.Listener<ReqT> result;
    try (ContextScope scope = context.attach()) {
      // Wrap the server call so that we can decorate the span
      // with the resulting status
      final TracingServerCall<ReqT, RespT> tracingServerCall =
          new TracingServerCall<>(context, call);
      // call other interceptors
      result = next.startCall(tracingServerCall, headers);
    } catch (final Throwable e) {
      if (span.phasedFinish()) {
        DECORATE.onError(span, e);
        DECORATE.beforeFinish(span);
        callIGCallbackRequestEnded(span);
        span.publish();
      }
      throw e;
    }

    // This ensures the server implementation can see the span in scope
    return new TracingServerCallListener<>(context, result);
  }

  static final class TracingServerCall<ReqT, RespT>
      extends ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT> {
    final AgentSpan span;
    private final Context context;

    TracingServerCall(final Context context, final ServerCall<ReqT, RespT> delegate) {
      super(delegate);
      this.span = fromContext(context);
      this.context = context;
    }

    @Override
    public void close(final Status status, final Metadata trailers) {
      DECORATE.onClose(span, status);
      try (final ContextScope scope = context.attach()) {
        delegate().close(status, trailers);
      } catch (final Throwable e) {
        DECORATE.onError(span, e);
        throw e;
      } finally {
        if (span.phasedFinish()) {
          DECORATE.beforeFinish(span);
          callIGCallbackRequestEnded(span);
          span.publish();
        }
      }
    }
  }

  public static final class TracingServerCallListener<ReqT>
      extends ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT> {
    private final AgentSpan span;
    private final Context context;

    TracingServerCallListener(final Context context, final ServerCall.Listener<ReqT> delegate) {
      super(delegate);
      this.span = fromContext(context);
      this.context = context;
    }

    @Override
    public void onMessage(final ReqT message) {
      final AgentSpan msgSpan =
          startSpan(DECORATE.instrumentationNames()[0], GRPC_MESSAGE, this.span.spanContext())
              .setTag("message.type", message.getClass().getName());
      DECORATE.afterStart(msgSpan);
      try (ContextScope scope = context.with(msgSpan).attach()) {
        callIGCallbackGrpcMessage(msgSpan, message);
        delegate().onMessage(message);
      } catch (final Throwable e) {
        // I'm not convinced we should actually be finishing the span here...
        if (span.phasedFinish()) {
          DECORATE.onError(msgSpan, e);
          DECORATE.beforeFinish(span);
          callIGCallbackRequestEnded(span);
          span.publish();
        }
        throw e;
      } finally {
        DECORATE.beforeFinish(msgSpan);
        msgSpan.finish();
      }
    }

    @Override
    public void onHalfClose() {
      try (final ContextScope scope = context.attach()) {
        delegate().onHalfClose();
      } catch (final Throwable e) {
        if (span.phasedFinish()) {
          DECORATE.onError(span, e);
          DECORATE.beforeFinish(span);
          callIGCallbackRequestEnded(span);
          span.publish();
        }
        throw e;
      }
    }

    @Override
    public void onCancel() {
      // Finishes span.
      try (final ContextScope scope = context.attach()) {
        delegate().onCancel();
        span.setTag("canceled", true);
      } catch (CancellationException e) {
        // No need to report an exception or mark as error that it was canceled.
        throw e;
      } catch (final Throwable e) {
        DECORATE.onError(span, e);
        throw e;
      } finally {
        if (span.phasedFinish()) {
          DECORATE.beforeFinish(span);
          callIGCallbackRequestEnded(span);
          span.publish();
        }
      }
    }

    @Override
    public void onComplete() {
      // Finishes span.
      try (final ContextScope scope = context.attach()) {
        delegate().onComplete();
      } catch (final Throwable e) {
        DECORATE.onError(span, e);
        throw e;
      } finally {
        /**
         * grpc has quite a few states that can finish the span. rather than track down the correct
         * combination of them to exclusively finish the span, use phasedFinish.
         */
        if (span.phasedFinish()) {
          DECORATE.beforeFinish(span);
          callIGCallbackRequestEnded(span);
          span.publish();
        }
      }
    }

    @Override
    public void onReady() {
      try (final ContextScope scope = context.attach()) {
        delegate().onReady();
      } catch (final Throwable e) {
        if (span.phasedFinish()) {
          DECORATE.onError(span, e);
          DECORATE.beforeFinish(span);
          callIGCallbackRequestEnded(span);
          span.publish();
        }
        throw e;
      }
    }
  }

  // IG helpers follow

  private static AgentSpanContext callIGCallbackRequestStarted(
      AgentTracer.TracerAPI cbp, Context parentContext) {
    AgentSpan extractedSpan = fromContext(parentContext);
    AgentSpanContext spanContext = extractedSpan == null ? null : extractedSpan.spanContext();
    Supplier<Flow<Object>> startedCbAppSec =
        cbp.getCallbackProvider(RequestContextSlot.APPSEC).getCallback(EVENTS.requestStarted());
    Supplier<Flow<Object>> startedCbIast =
        cbp.getCallbackProvider(RequestContextSlot.IAST).getCallback(EVENTS.requestStarted());

    if (startedCbAppSec == null && startedCbIast == null) {
      return spanContext;
    }

    TagContext tagContext = null;
    if (spanContext == null) {
      tagContext = new TagContext();
    } else if (spanContext instanceof TagContext) {
      tagContext = (TagContext) spanContext;
    }
    if (tagContext != null) {
      if (startedCbAppSec != null) {
        Flow<Object> flowAppSec = startedCbAppSec.get();
        tagContext.withRequestContextDataAppSec(flowAppSec.getResult());
      }
      if (startedCbIast != null) {
        Flow<Object> flowIast = startedCbIast.get();
        tagContext.withRequestContextDataIast(flowIast.getResult());
      }
      return tagContext;
    }

    return spanContext;
  }

  private static <ReqT, RespT> void callIGCallbackClientAddress(
      CallbackProvider cbp, RequestContext ctx, ServerCall<ReqT, RespT> call) {
    TriFunction<RequestContext, String, Integer, Flow<Void>> cb =
        cbp.getCallback(EVENTS.requestClientSocketAddress());
    if (cb == null) {
      return;
    }
    Object remoteAddress = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
    if (remoteAddress == null) {
      // Armeria does not set the gRPC transport attribute, so ask its own request context
      remoteAddress = ArmeriaPeerAddress.current();
    }
    InetSocketAddress peer = ArmeriaPeerAddress.toInetPeer(remoteAddress);
    if (peer == null) {
      return;
    }

    // Not getHostString(): it returns a host name once anyone has called getHostName()
    String ip = peer.getAddress().getHostAddress();
    reportIgnoredBlock(ctx, cb.apply(ctx, ip, peer.getPort()));
  }

  private static void callIGCallbackHeaders(
      CallbackProvider cbp, RequestContext reqCtx, Metadata metadata) {
    TriConsumer<RequestContext, String, String> headerCb = cbp.getCallback(EVENTS.requestHeader());
    Function<RequestContext, Flow<Void>> headerEndCb = cbp.getCallback(EVENTS.requestHeaderDone());
    if (headerCb == null || headerEndCb == null) {
      return;
    }
    for (String key : metadata.keys()) {
      if (!key.endsWith(Metadata.BINARY_HEADER_SUFFIX) && !key.startsWith(":")) {
        Metadata.Key<String> mdKey = KEY_CACHE.computeIfAbsent(key, KEY_MAKER);
        for (String value : metadata.getAll(mdKey)) {
          headerCb.accept(reqCtx, key, value);
        }
      }
    }

    reportIgnoredBlock(reqCtx, headerEndCb.apply(reqCtx));
  }

  private static void callIGCallbackRequestEnded(@Nonnull final AgentSpan span) {
    CallbackProvider cbp = tracer().getUniversalCallbackProvider();
    if (cbp == null) {
      return;
    }
    RequestContext requestContext = span.getRequestContext();
    if (requestContext != null) {
      BiFunction<RequestContext, IGSpanInfo, Flow<Void>> callback =
          cbp.getCallback(EVENTS.requestEnded());
      if (callback != null) {
        callback.apply(requestContext, span);
      }
    }
  }

  private static <ReqT, RespT> void callIGCallbackGrpcServerMethod(
      CallbackProvider cbp, RequestContext ctx, MethodDescriptor<ReqT, RespT> methodDescriptor) {
    String method = methodDescriptor.getFullMethodName();
    BiFunction<RequestContext, String, Flow<Void>> cb = cbp.getCallback(EVENTS.grpcServerMethod());
    if (method == null || cb == null) {
      return;
    }
    reportIgnoredBlock(ctx, cb.apply(ctx, method));
  }

  private static void callIGCallbackGrpcMessage(@Nonnull final AgentSpan span, Object obj) {
    if (obj == null) {
      return;
    }

    CallbackProvider cbpAppsec = tracer().getCallbackProvider(RequestContextSlot.APPSEC);
    CallbackProvider cbpIast = tracer().getCallbackProvider(RequestContextSlot.IAST);
    if (cbpAppsec == null && cbpIast == null) {
      return;
    }
    RequestContext requestContext = span.getRequestContext();
    if (requestContext == null) {
      return;
    }

    if (cbpAppsec != null) {
      BiFunction<RequestContext, Object, Flow<Void>> callback =
          cbpAppsec.getCallback(EVENTS.grpcServerRequestMessage());
      if (callback != null) {
        reportIgnoredBlock(requestContext, callback.apply(requestContext, obj));
      }
    }

    if (cbpIast != null) {
      BiFunction<RequestContext, Object, Flow<Void>> callback =
          cbpIast.getCallback(EVENTS.grpcServerRequestMessage());
      if (callback != null) {
        callback.apply(requestContext, obj);
      }
    }
  }

  /**
   * Reports a blocking AppSec decision as a block failure. gRPC instrumentation is monitoring-only
   * by design: AppSec block actions are not enforced (the call is always forwarded to the
   * delegate), so they are reported via {@link AppSecContext#reportBlockFailure()} for the {@code
   * block_failure} telemetry to reflect that the request was not blocked.
   */
  private static void reportIgnoredBlock(final RequestContext reqCtx, final Flow<?> flow) {
    if (flow == null) {
      return;
    }
    Flow.Action action = flow.getAction();
    if (action == null || !action.isBlocking()) {
      return;
    }
    Object appSecCtx = reqCtx.getData(RequestContextSlot.APPSEC);
    if (appSecCtx instanceof AppSecContext) {
      ((AppSecContext) appSecCtx).reportBlockFailure();
    }
  }
}
