package datadog.trace.instrumentation.java.concurrent.virtualthread;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.capture;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.endTaskScope;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.logicalTaskOf;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.startTaskScope;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RunnableFuture;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.Advice.OnMethodEnter;
import net.bytebuddy.asm.Advice.OnMethodExit;

/**
 * Instruments {@code TaskRunner}, internal runnable for {@code ThreadPerTaskExecutor} (JDK 19+ as
 * preview, 21+ as stable), the executor with default virtual thread factory.
 */
@SuppressWarnings("unused")
@AutoService(InstrumenterModule.class)
public final class TaskRunnerInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForBootstrap, Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public TaskRunnerInstrumentation() {
    super("java_concurrent", "task-runner");
  }

  @Override
  public String instrumentedType() {
    return "java.util.concurrent.ThreadPerTaskExecutor$TaskRunner";
  }

  @Override
  public boolean isEnabled() {
    return JavaVirtualMachine.isJavaVersionAtLeast(19) && super.isEnabled();
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>();
    stores.put("java.lang.Runnable", State.class.getName());
    // read only, for the CPA task of the wrapped task
    stores.put("java.util.concurrent.ForkJoinTask", State.class.getName());
    stores.put("java.util.concurrent.RunnableFuture", State.class.getName());
    return stores;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(isConstructor(), getClass().getName() + "$Construct");
    transformer.applyAdvice(isMethod().and(named("run")), getClass().getName() + "$Run");
  }

  public static final class Construct {
    @OnMethodExit(suppress = Throwable.class)
    public static void captureScope(
        @Advice.This Runnable runner, @Advice.FieldValue("task") Runnable task) {
      LogicalTask inner = null;
      if (LogicalTasks.CONFIGURED) {
        // the runner only runs the submitted task: its CPA task is that task's, if one was forked
        if (task instanceof ForkJoinTask) {
          inner =
              logicalTaskOf(
                  InstrumentationContext.get(ForkJoinTask.class, State.class)
                      .get((ForkJoinTask<?>) task));
        } else if (task instanceof RunnableFuture) {
          inner =
              logicalTaskOf(
                  InstrumentationContext.get(RunnableFuture.class, State.class)
                      .get((RunnableFuture<?>) task));
        } else {
          inner = logicalTaskOf(InstrumentationContext.get(Runnable.class, State.class).get(task));
        }
      }
      capture(InstrumentationContext.get(Runnable.class, State.class), runner, task, inner);
    }
  }

  public static final class Run {
    @OnMethodEnter(suppress = Throwable.class)
    public static ContextScope activate(@Advice.This Runnable task) {
      return startTaskScope(InstrumentationContext.get(Runnable.class, State.class), task);
    }

    @OnMethodExit(suppress = Throwable.class)
    public static void close(@Advice.Enter ContextScope scope) {
      endTaskScope(scope);
    }
  }
}
