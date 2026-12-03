package datadog.trace.instrumentation.java.completablefuture;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.instrumentation.java.completablefuture.CompletableFutureUniCompletionInstrumentation.COMPLETABLE_FUTURE;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;

/**
 * CPA relay edge of {@code MinimalStage.toCompletableFuture()} (JDK 9+), which {@link
 * CompletableFutureCombinatorInstrumentation} cannot reach since the method is declared in the
 * minimal stage. See {@code CompletableFutureCombinatorInstrumentation.Copy}.
 */
public final class CompletableFutureMinimalStageInstrumentation
    implements Instrumenter.ForBootstrap, Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return COMPLETABLE_FUTURE + "$MinimalStage";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(named("toCompletableFuture")).and(takesArguments(0)),
        getClass().getName() + "$ToCompletableFuture");
  }

  public static final class ToCompletableFuture {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This CompletableFuture<?> source, @Advice.Return CompletableFuture<?> converted) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.recordRelay(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            converted,
            source);
      }
    }
  }
}
