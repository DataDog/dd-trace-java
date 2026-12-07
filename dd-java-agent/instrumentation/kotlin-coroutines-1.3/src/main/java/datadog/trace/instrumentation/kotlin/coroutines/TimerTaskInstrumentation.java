package datadog.trace.instrumentation.kotlin.coroutines;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import net.bytebuddy.asm.Advice;

/**
 * CPA only: marks the thread while an event loop runs the task of an expired {@code delay}, so the
 * resume it triggers adds no edge: no task of the trace owns the timer, and the task the thread
 * runs (the parked caller of {@code runBlocking}) did not cause the resume.
 */
public class TimerTaskInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return "kotlinx.coroutines.EventLoopImplBase$DelayedResumeTask";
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
      return LogicalTasks.hasLiveTraces() && DatadogThreadContextElement.enterTimerTask();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter boolean entered) {
      if (entered) {
        DatadogThreadContextElement.exitTimerTask();
      }
    }
  }
}
