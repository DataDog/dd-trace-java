package datadog.trace.instrumentation.okhttp43;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import net.bytebuddy.asm.Advice;

/**
 * Runs the runner's loop for Shared. One loop runs the tasks of every queue, so the code it runs
 * between tasks belongs to no test, whatever the context of the thread that runs it. Each task runs
 * for the owner its schedule took.
 */
public final class TaskRunnerLoopInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    // the Runnable that TaskRunner hands its backend to run the loop
    return "okhttp3.internal.concurrent.TaskRunner$runnable$1";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("run")).and(takesNoArguments()),
        TaskRunnerLoopInstrumentation.class.getName() + "$RunAdvice");
  }

  public static class RunAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean startLoop(@Advice.Local("previous") TaskOwner previous) {
      if (!TaskOwner.isEnabled()) {
        return false;
      }
      previous = ProbeRecorder.startTask(TaskOwner.SHARED);
      return true;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void endLoop(
        @Advice.Enter boolean started, @Advice.Local("previous") TaskOwner previous) {
      if (started) {
        ProbeRecorder.endTask(previous);
      }
    }
  }
}
