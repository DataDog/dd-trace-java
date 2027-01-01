package datadog.trace.instrumentation.grpc.client;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.grpc.client.GrpcClientDecorator.DECORATE;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Collections;
import net.bytebuddy.asm.Advice;

public final class MessagesAvailableInstrumentation
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "io.grpc.internal.ClientCallImpl$ClientStreamListenerImpl$1MessagesAvailable",
      "io.grpc.internal.ClientCallImpl$ClientStreamListenerImpl$1MessageRead"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(isConstructor(), getClass().getName() + "$Capture");
    if (InstrumenterConfig.get()
        .isIntegrationEnabled(Collections.singleton("grpc-message"), false)) {
      transformer.applyAdvice(named("runInContext"), getClass().getName() + "$ReceiveMessages");
    }
  }

  @AppliesOn(CONTEXT_TRACKING)
  public static final class Capture {
    @Advice.OnMethodExit
    public static void capture(@Advice.This Runnable task) {
      AdviceUtils.capture(InstrumentationContext.get(Runnable.class, State.class), task);
    }
  }

  public static final class ReceiveMessages {
    @Advice.OnMethodEnter
    public static ContextScope before() {
      final Context parentContext = currentContext();
      AgentSpan messageSpan = DECORATE.startMessage(spanFromContext(parentContext));
      return messageSpan == null ? null : parentContext.with(messageSpan).attach();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void after(@Advice.Enter ContextScope scope) {
      if (null != scope) {
        scope.close();
        spanFromScope(scope).finish();
      }
    }
  }
}
