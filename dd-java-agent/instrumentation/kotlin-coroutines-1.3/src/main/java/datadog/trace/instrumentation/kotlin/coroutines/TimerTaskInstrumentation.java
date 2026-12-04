package datadog.trace.instrumentation.kotlin.coroutines;

import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import net.bytebuddy.asm.Advice;

/**
 * CPA only: marks the thread while an event loop runs the task of an expired timer ({@code
 * DelayedResumeTask} of a {@code delay}, {@code DelayedRunnableTask} of a timeout handle), so the
 * resumes it triggers add no edge: no task of the trace owns the timer, and the task the thread
 * runs (the parked caller of {@code runBlocking}) did not cause them.
 */
public class TimerTaskInstrumentation
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "kotlinx.coroutines.EventLoopImplBase$DelayedResumeTask",
      "kotlinx.coroutines.EventLoopImplBase$DelayedRunnableTask"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    if (LogicalTasks.CONFIGURED) {
      transformer.applyAdvice(
          isMethod().and(named("run")).and(takesNoArguments()),
          TimerTaskInstrumentation.class.getName() + "$TimerTaskAdvice");
    }
  }

  public static class TimerTaskAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean enter() {
      return LogicalTasks.hasLiveTraces() && TimerTasks.enter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter boolean entered) {
      if (entered) {
        TimerTasks.exit();
      }
    }
  }
}
