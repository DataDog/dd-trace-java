package datadog.trace.instrumentation.guava10;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import com.google.common.util.concurrent.AbstractFuture;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;

/**
 * Ends the CPA segment of a task that blocks in {@code AbstractFuture.get} and links it to the task
 * that completes the future, or to 0 when the completer is outside the trace. The completion
 * methods name the completer before the future wakes its waiters, unless it is already done.
 */
@AutoService(InstrumenterModule.class)
public class ListenableFutureWaitInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public ListenableFutureWaitInstrumentation() {
    super("guava");
  }

  @Override
  public String instrumentedType() {
    return "com.google.common.util.concurrent.AbstractFuture";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      this.packageName + ".GuavaCompletion",
      this.packageName + ".GuavaCompletion$Bridge",
      this.packageName + ".GuavaCompletion$SameThread",
    };
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>(2);
    stores.put(
        "com.google.common.util.concurrent.AbstractFuture", ForeignFutureBridge.class.getName());
    stores.put(CompletableFuture.class.getName(), LogicalFutureState.class.getName());
    return stores;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("get").and(isPublic()),
        ListenableFutureWaitInstrumentation.class.getName() + "$Wait");
    transformer.applyAdvice(
        named("set").or(named("setException")).and(takesArguments(1)),
        ListenableFutureWaitInstrumentation.class.getName() + "$Complete");
    transformer.applyAdvice(
        named("cancel").and(isPublic()).and(takesArguments(1)),
        ListenableFutureWaitInstrumentation.class.getName() + "$Complete");
  }

  public static class Wait {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Object enter(@Advice.This final AbstractFuture<?> future) {
      return GuavaCompletion.enterWait(
          future,
          InstrumentationContext.get(AbstractFuture.class, ForeignFutureBridge.class),
          InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class));
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter final Object wait) {
      if (wait != null) {
        ForeignFutureBridge.exitWait(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class), wait);
      }
    }

    private static void muzzleCheck(final AbstractFuture<?> future) throws Exception {
      future.get();
    }
  }

  public static class Complete {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(@Advice.This final AbstractFuture<?> future) {
      GuavaCompletion.onCompletion(
          future, InstrumentationContext.get(AbstractFuture.class, ForeignFutureBridge.class));
    }
  }
}
