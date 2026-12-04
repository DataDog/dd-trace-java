package datadog.trace.instrumentation.kotlin.coroutines;

import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import kotlinx.coroutines.CancellableContinuationImpl;
import net.bytebuddy.asm.Advice;

/**
 * CPA only: a coroutine suspended in {@code await}, {@code join}, {@code delay} or a similar call
 * resumes through {@code resumeImpl}, whichever way it is resumed ({@code resumeWith}, {@code
 * resume}, or the undispatched resume of a timer). The task that resumes it gets the edge to the
 * task of the resumed coroutine, which is queued by its dispatcher from then on. A timer's resume
 * gets no edge: see {@link DatadogThreadContextElement#enterTimerTask}.
 */
public class CancellableContinuationInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return "kotlinx.coroutines.CancellableContinuationImpl";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    if (LogicalTasks.CONFIGURED) {
      // resumeImpl before 1.9, resumeImpl$kotlinx_coroutines_core (an internal member) after
      transformer.applyAdvice(
          nameStartsWith("resumeImpl"),
          CancellableContinuationInstrumentation.class.getName() + "$ResumeAdvice");
    }
  }

  public static class ResumeAdvice {
    // on enter: an unconfined resume runs the coroutine on this thread before resumeImpl returns
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void beforeResume(@Advice.This CancellableContinuationImpl<?> continuation) {
      // an inactive continuation was resumed or cancelled: this resume is dropped. A timer's resume
      // has no causing task: its thread runs the context of the caller parked in the event loop.
      if (LogicalTasks.hasLiveTraces()
          && continuation.isActive()
          && !DatadogThreadContextElement.resumedByTimer()) {
        DatadogThreadContextElement.resumed(continuation.getContext());
      }
    }
  }
}
