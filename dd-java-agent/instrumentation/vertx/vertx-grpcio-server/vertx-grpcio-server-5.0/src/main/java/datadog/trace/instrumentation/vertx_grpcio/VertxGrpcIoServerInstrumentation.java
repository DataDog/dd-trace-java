package datadog.trace.instrumentation.vertx_grpcio;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.instrumentation.grpc.server.TracingServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import net.bytebuddy.asm.Advice;

@AutoService(InstrumenterModule.class)
public final class VertxGrpcIoServerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public VertxGrpcIoServerInstrumentation() {
    super("vertx-grpcio-server", "vertx", "grpc", "grpc-server");
  }

  @Override
  public String instrumentedType() {
    return "io.vertx.grpcio.server.impl.GrpcIoServiceBridgeImpl";
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    return new Reference[] {
      new Reference.Builder(instrumentedType())
          .withMethod(new String[0], 0, "<init>", "V", "Lio/grpc/ServerServiceDefinition;")
          .build()
    };
  }

  @Override
  public boolean isHelperClass(String className) {
    return className.startsWith("datadog.trace.instrumentation.grpc.server.");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor()
            .and(takesArguments(1))
            .and(takesArgument(0, named("io.grpc.ServerServiceDefinition"))),
        getClass().getName() + "$BridgeAdvice");
  }

  public static final class BridgeAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.Argument(value = 0, readOnly = false) ServerServiceDefinition definition) {
      definition = ServerInterceptors.intercept(definition, TracingServerInterceptor.INSTANCE);
    }
  }
}
