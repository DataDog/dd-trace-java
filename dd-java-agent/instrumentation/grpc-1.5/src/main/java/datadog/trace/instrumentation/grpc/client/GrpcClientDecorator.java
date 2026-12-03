package datadog.trace.instrumentation.grpc.client;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.api.datastreams.DataStreamsContext.fromTags;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.create;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import datadog.context.Context;
import datadog.context.propagation.CarrierSetter;
import datadog.trace.api.Config;
import datadog.trace.api.GenericClassValue;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.ClientDecorator;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import java.util.BitSet;
import java.util.Set;
import java.util.function.Function;

public class GrpcClientDecorator extends ClientDecorator {
  public static final CharSequence OPERATION_NAME =
      UTF8BytesString.create(
          SpanNaming.instance().namingSchema().client().operationForProtocol("grpc"));
  public static final CharSequence COMPONENT_NAME = UTF8BytesString.create("grpc-client");
  public static final CharSequence GRPC_MESSAGE = UTF8BytesString.create("grpc.message");

  private static DataStreamsContext createDsmContext() {
    return fromTags(create("grpc", OUTBOUND));
  }

  public static final GrpcClientDecorator DECORATE = new GrpcClientDecorator();

  private static final Set<String> IGNORED_METHODS = Config.get().getGrpcIgnoredOutboundMethods();
  private static final BitSet CLIENT_ERROR_STATUSES = Config.get().getGrpcClientErrorStatuses();

  private static final ClassValue<UTF8BytesString> MESSAGE_TYPES =
      GenericClassValue.of(
          // Uses inner class for predictable name for Instrumenter.Default.helperClassNames()
          new Function<Class<?>, UTF8BytesString>() {
            @Override
            public UTF8BytesString apply(Class<?> input) {
              return UTF8BytesString.create(input.getName());
            }
          });

  private static final DDCache<String, String> RPC_SERVICE_CACHE = DDCaches.newFixedSizeCache(64);

  /** Context store keys and value of the CPA remote call task of a sampled call. */
  public static final String CLIENT_CALL_IMPL = "io.grpc.internal.ClientCallImpl";

  public static final String LISTENER_IMPL =
      "io.grpc.internal.ClientCallImpl$ClientStreamListenerImpl";
  public static final String LOGICAL_TASK =
      "datadog.trace.bootstrap.instrumentation.api.LogicalTask";

  private static final DDCache<String, String> REMOTE_CALL_TYPES = DDCaches.newFixedSizeCache(64);

  /**
   * Returns the CPA task type of a call of {@code method}, e.g. {@code
   * remote:grpc:UNARY:pkg.Service/Method}: the service comes before the {@code /}.
   */
  public static String remoteCallType(MethodDescriptor<?, ?> method) {
    final MethodDescriptor.MethodType type = method.getType();
    return REMOTE_CALL_TYPES.computeIfAbsent(
        method.getFullMethodName(),
        name -> LogicalTasks.REMOTE_CALL_PREFIX + "grpc:" + type + ":" + name);
  }

  public UTF8BytesString requestMessageType(MethodDescriptor<?, ?> method) {
    return messageType(method.getRequestMarshaller());
  }

  public UTF8BytesString responseMessageType(MethodDescriptor<?, ?> method) {
    return messageType(method.getResponseMarshaller());
  }

  private UTF8BytesString messageType(MethodDescriptor.Marshaller<?> marshaller) {
    return marshaller instanceof MethodDescriptor.ReflectableMarshaller
        ? MESSAGE_TYPES.get(
            ((MethodDescriptor.ReflectableMarshaller<?>) marshaller).getMessageClass())
        : null;
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"grpc", "grpc-client"};
  }

  @Override
  protected CharSequence component() {
    return COMPONENT_NAME;
  }

  @Override
  protected CharSequence spanType() {
    return InternalSpanTypes.RPC;
  }

  @Override
  protected String service() {
    return null;
  }

  /** The call tasks of {@code ClientCallImplInstrumentation} are exact. */
  @Override
  protected boolean forksExactRemoteCall() {
    return true;
  }

  public <ReqT, RespT> AgentSpan startCall(MethodDescriptor<ReqT, RespT> method) {
    if (IGNORED_METHODS.contains(method.getFullMethodName())) {
      // if the method is ignored we want to preserve the old behaviour and not make injection
      // happen
      return AgentTracer.blackholeSpan();
    }
    AgentSpan span =
        startSpan(COMPONENT_NAME.toString(), OPERATION_NAME)
            .setTag("request.type", requestMessageType(method))
            .setTag("response.type", responseMessageType(method))
            // method.getServiceName() may not be available on some grpc versions
            .setTag(
                Tags.RPC_SERVICE,
                RPC_SERVICE_CACHE.computeIfAbsent(
                    method.getFullMethodName(), MethodDescriptor::extractFullServiceName));
    span.setResourceName(method.getFullMethodName());
    afterStart(span);
    return span;
  }

  public <C> void injectContext(Context context, final C request, CarrierSetter<C> setter) {
    if (traceConfig().isDataStreamsEnabled()) {
      context = context.with(createDsmContext());
    }
    defaultPropagator().inject(context, request, setter);
  }

  public void onClose(final AgentSpan span, final Status status) {
    span.setTag("status.code", status.getCode().name());
    span.setTag("grpc.status.code", status.getCode().name());
    span.setTag(InstrumentationTags.GRPC_STATUS_CODE, status.getCode().value());
    span.setTag("status.description", status.getDescription());

    // TODO why is there a mismatch between client / server for calling the onError method?
    onError(span, status.getCause());
    span.setError(CLIENT_ERROR_STATUSES.get(status.getCode().value()));
  }
}
