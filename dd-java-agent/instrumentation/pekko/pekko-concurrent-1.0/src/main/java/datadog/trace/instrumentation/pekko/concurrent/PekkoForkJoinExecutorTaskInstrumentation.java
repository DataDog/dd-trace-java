package datadog.trace.instrumentation.pekko.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.cancelTask;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.capture;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.endTaskScope;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.startTaskScope;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ForkJoinTask;
import net.bytebuddy.asm.Advice;

/** Propagates context for Pekko's runnable adapter when the JDK fork-join hooks are disabled. */
@AutoService(InstrumenterModule.class)
public final class PekkoForkJoinExecutorTaskInstrumentation
    extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  private static final String PEKKO_TASK =
      "org.apache.pekko.dispatch.ForkJoinExecutorConfigurator$PekkoForkJoinTask";

  public PekkoForkJoinExecutorTaskInstrumentation() {
    super("java_concurrent", "pekko_concurrent");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled()
        && !InstrumenterConfig.get()
            .isIntegrationEnabled(asList("java_concurrent", "fjp"), defaultEnabled());
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("java.util.concurrent.ForkJoinTask", State.class.getName());
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(this, new PoolSubmissionInstrumentation(), new TaskCompletionInstrumentation());
  }

  @Override
  public String instrumentedType() {
    return PEKKO_TASK;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("exec")).and(takesArguments(0)), getClass().getName() + "$Exec");
  }

  @SuppressWarnings("rawtypes")
  public static final class Exec {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope before(@Advice.This ForkJoinTask task) {
      return startTaskScope(InstrumentationContext.get(ForkJoinTask.class, State.class), task);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void after(@Advice.Enter ContextScope scope) {
      endTaskScope(scope);
    }
  }

  static final class PoolSubmissionInstrumentation
      implements Instrumenter.ForBootstrap,
          Instrumenter.ForSingleType,
          Instrumenter.HasMethodAdvice {
    @Override
    public String instrumentedType() {
      return "java.util.concurrent.ForkJoinPool";
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      // Both Pekko fork-join pools delegate runnable submissions to this overload.
      transformer.applyAdvice(
          isMethod()
              .and(named("execute"))
              .and(takesArguments(1))
              .and(takesArgument(0, named("java.util.concurrent.ForkJoinTask"))),
          PekkoForkJoinExecutorTaskInstrumentation.class.getName() + "$Submit");
    }
  }

  @SuppressWarnings("rawtypes")
  public static final class Submit {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean before(@Advice.Argument(0) ForkJoinTask task) {
      if (task != null && PEKKO_TASK.equals(task.getClass().getName())) {
        capture(InstrumentationContext.get(ForkJoinTask.class, State.class), task);
        return true;
      }
      return false;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void after(
        @Advice.Argument(0) ForkJoinTask task,
        @Advice.Enter boolean pekkoTask,
        @Advice.Thrown Throwable error) {
      if (pekkoTask && (error != null || task.isDone())) {
        cancelTask(InstrumentationContext.get(ForkJoinTask.class, State.class), task);
      }
    }
  }

  static final class TaskCompletionInstrumentation
      implements Instrumenter.ForBootstrap,
          Instrumenter.ForSingleType,
          Instrumenter.HasMethodAdvice {
    @Override
    public String instrumentedType() {
      return "java.util.concurrent.ForkJoinTask";
    }

    @Override
    public void methodAdvice(MethodTransformer transformer) {
      transformer.applyAdvice(
          isMethod()
              .and(
                  namedOneOf(
                      "cancel",
                      "trySetCancelled",
                      "complete",
                      "quietlyComplete",
                      "completeExceptionally")),
          PekkoForkJoinExecutorTaskInstrumentation.class.getName() + "$Complete");
    }
  }

  @SuppressWarnings("rawtypes")
  public static final class Complete {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void after(@Advice.This ForkJoinTask task) {
      if (PEKKO_TASK.equals(task.getClass().getName()) && task.isDone()) {
        cancelTask(InstrumentationContext.get(ForkJoinTask.class, State.class), task);
      }
    }
  }
}
