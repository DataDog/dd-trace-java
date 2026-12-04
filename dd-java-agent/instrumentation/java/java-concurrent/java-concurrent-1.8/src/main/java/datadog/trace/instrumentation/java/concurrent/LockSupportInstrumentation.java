package datadog.trace.instrumentation.java.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.instrumentation.java.concurrent.ConcurrentInstrumentationNames.EXECUTOR_INSTRUMENTATION_NAME;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import net.bytebuddy.asm.Advice;

/**
 * CPA only: a task of a sampled trace that unparks a thread is recorded as that thread's unparker;
 * the sampled task that wakes from its park (a {@code BlockingQueue.take}, a lock, a condition)
 * gets a COMPLETE edge from it. Both advices hold only the {@link LogicalTasks#mayRunSampledTask}
 * gate on the path of an unsampled thread, which allocates nothing. Opt-in ({@code
 * profiling.cpa.park.edges}): off, {@code LockSupport} is not instrumented.
 */
@AutoService(InstrumenterModule.class)
public final class LockSupportInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForBootstrap, Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public LockSupportInstrumentation() {
    super(EXECUTOR_INSTRUMENTATION_NAME);
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && LogicalTasks.PARK_EDGES;
  }

  @Override
  public String instrumentedType() {
    return "java.util.concurrent.locks.LockSupport";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(isStatic())
            .and(namedOneOf("park", "parkNanos", "parkUntil")),
        getClass().getName() + "$Park");
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(isStatic()).and(named("unpark")),
        getClass().getName() + "$Unpark");
  }

  public static final class Park {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Object enter() {
      return LogicalTasks.mayRunSampledTask() ? LogicalTasks.enterPark() : null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter Object park) {
      if (park != null) {
        LogicalTasks.exitPark(park);
      }
    }
  }

  public static final class Unpark {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(@Advice.Argument(0) Thread thread) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalTasks.onUnpark(thread);
      }
    }
  }
}
