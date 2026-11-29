package datadog.trace.instrumentation.okhttp43;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.asm.Advice;
import okhttp3.internal.concurrent.Task;

/**
 * Takes the coverage owner of a task when a caller schedules it. Every schedule goes through {@code
 * scheduleAndDecide}; the runner's own schedule after a run passes {@code recurrence}.
 */
public final class TaskQueueInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return "okhttp3.internal.concurrent.TaskQueue";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            // an internal Kotlin function, which the compiler names after the module
            .and(namedOneOf("scheduleAndDecide$okhttp", "scheduleAndDecide"))
            .and(takesArguments(3))
            .and(takesArgument(0, named(OkHttpTaskModule.TASK_CLASS_NAME)))
            .and(takesArgument(1, long.class))
            .and(takesArgument(2, boolean.class)),
        TaskQueueInstrumentation.class.getName() + "$ScheduleAdvice");
  }

  public static class ScheduleAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void takeOwner(
        @Advice.Argument(0) Task task, @Advice.Argument(2) boolean recurrence) {
      if (!recurrence) {
        TaskOwners.scheduled(InstrumentationContext.get(Task.class, AtomicReference.class), task);
      }
    }
  }
}
