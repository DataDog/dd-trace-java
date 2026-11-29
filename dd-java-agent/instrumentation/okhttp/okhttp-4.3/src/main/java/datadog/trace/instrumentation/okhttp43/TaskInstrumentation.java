package datadog.trace.instrumentation.okhttp43;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import okhttp3.internal.concurrent.Task;

/**
 * Runs each run of a task for the owner its schedule took, and gives the thread back its owner when
 * the run ends, normally or by a throw. A task with no owner runs for the owner of the code that
 * runs it, which in the runner's loop is Shared.
 */
public final class TaskInstrumentation
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  @Override
  public String hierarchyMarkerType() {
    return OkHttpTaskModule.TASK_CLASS_NAME;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return extendsClass(named(hierarchyMarkerType()));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("runOnce")).and(takesNoArguments()).and(returns(long.class)),
        TaskInstrumentation.class.getName() + "$RunOnceAdvice");
  }

  public static class RunOnceAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static TaskOwner startRun(
        @Advice.This Task task, @Advice.Local("previous") TaskOwner previous) {
      TaskOwner owner =
          TaskOwners.take(InstrumentationContext.get(Task.class, AtomicReference.class), task);
      if (owner != null) {
        previous = ProbeRecorder.startTask(owner);
      }
      return owner;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void endRun(
        @Advice.This Task task,
        @Advice.Enter TaskOwner owner,
        @Advice.Local("previous") TaskOwner previous,
        @Advice.Return long delayNanos,
        @Advice.Thrown Throwable thrown) {
      if (owner == null) {
        return;
      }
      ProbeRecorder.endTask(previous);
      // -1 or a throw ends the task: the runner does not schedule it again
      if (thrown == null && delayNanos != -1L) {
        TaskOwners.giveBack(
            InstrumentationContext.get(Task.class, AtomicReference.class), task, owner);
      }
    }
  }
}
