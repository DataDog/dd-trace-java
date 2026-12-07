package datadog.trace.instrumentation.guava10;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import com.google.common.util.concurrent.AbstractFuture;
import datadog.context.Context;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ExecutorInstrumentationUtils;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ForeignFutureBridge;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import datadog.trace.bootstrap.instrumentation.java.concurrent.RunnableWrapper;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.bytebuddy.asm.Advice;

@AutoService(InstrumenterModule.class)
public class ListenableFutureInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public ListenableFutureInstrumentation() {
    super("guava");
  }

  @Override
  public String instrumentedType() {
    return "com.google.common.util.concurrent.AbstractFuture";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      this.packageName + ".GuavaAsyncResultExtension",
      this.packageName + ".GuavaCompletion",
      this.packageName + ".GuavaCompletion$Bridge",
      this.packageName + ".GuavaCompletion$SameThread",
    };
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>(4);
    stores.put(Runnable.class.getName(), State.class.getName());
    stores.put(
        "com.google.common.util.concurrent.AbstractFuture", ForeignFutureBridge.class.getName());
    stores.put(CompletableFuture.class.getName(), LogicalFutureState.class.getName());
    return stores;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("addListener").and(takesArguments(Runnable.class, Executor.class)),
        ListenableFutureInstrumentation.class.getName() + "$AddListenerAdvice");
  }

  public static class AddListenerAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static State addListenerEnter(
        @Advice.This final AbstractFuture<?> future,
        @Advice.Argument(value = 0, readOnly = false) Runnable task) {
      if (task instanceof SkipCompletableFutureContextCapture) {
        return null; // the completion bridge of a CPA wait or listener
      }
      final Context context = currentContext();
      if (context != rootContext()) {
        final Runnable newTask = RunnableWrapper.wrapIfNeeded(task);
        // It is important to check potentially wrapped task if we can instrument task in this
        // executor. Some executors do not support wrapped tasks.
        if (ExecutorInstrumentationUtils.shouldAttachStateToTask(newTask, context)) {
          task = newTask;
          final ContextStore<Runnable, State> contextStore =
              InstrumentationContext.get(Runnable.class, State.class);
          final State state =
              ExecutorInstrumentationUtils.setupState(contextStore, newTask, context);
          if (LogicalTasks.CONFIGURED) {
            GuavaCompletion.awaitCompletion(
                future,
                state,
                InstrumentationContext.get(AbstractFuture.class, ForeignFutureBridge.class),
                InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class));
          }
          return state;
        }
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void addListenerExit(
        @Advice.Enter final State state, @Advice.Thrown final Throwable throwable) {
      ExecutorInstrumentationUtils.cleanUpOnMethodExit(state, throwable);
    }

    private static void muzzleCheck(final AbstractFuture<?> future) {
      future.addListener(null, null);
    }
  }
}
