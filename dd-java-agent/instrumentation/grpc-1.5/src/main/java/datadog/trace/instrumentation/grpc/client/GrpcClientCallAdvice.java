package datadog.trace.instrumentation.grpc.client;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.instrumentation.grpc.client.GrpcClientDecorator.DECORATE;
import static datadog.trace.instrumentation.grpc.client.GrpcInjectAdapter.SETTER;

import datadog.context.ContextScope;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import net.bytebuddy.asm.Advice;

public final class GrpcClientCallAdvice {
  private GrpcClientCallAdvice() {}

  @AppliesOn(CONTEXT_TRACKING)
  public static final class InjectContext {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void before(@Advice.Argument(1) Metadata headers) {
      AgentSpan span = activeSpan();
      if (span == null) {
        return;
      }
      DECORATE.injectContext(span, headers, SETTER);
    }
  }

  public static final class ActivateSpan {
    @Advice.OnMethodEnter
    public static ContextScope before(@Advice.This ClientCall<?, ?> call) {
      AgentSpan span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).get(call);
      if (null != span) {
        return activateSpan(span);
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void after(@Advice.Enter ContextScope scope) {
      if (null != scope) {
        scope.close();
      }
    }
  }
}
