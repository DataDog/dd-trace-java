package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.shouldCapture;

import datadog.context.Context;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;

/** Transfers a scheduler submission's continuation to its task holder before publication. */
public final class AkkaSchedulerContext {
  private static final ThreadLocal<Submission> PENDING = new ThreadLocal<>();

  private AkkaSchedulerContext() {}

  public static Submission enter() {
    Context context = Context.current();
    State state = null;
    if (shouldCapture(context)) {
      state = State.FACTORY.create();
      state.captureAndSetContinuation(context);
    }
    Submission previous = PENDING.get();
    if (state == null && previous == null) {
      return null;
    }
    Submission submission = new Submission(previous, state);
    PENDING.set(submission);
    return submission;
  }

  public static void attach(Object holder, ContextStore<Object, State> store) {
    Submission submission = PENDING.get();
    if (submission != null && submission.state != null && !submission.attached) {
      store.put(holder, submission.state);
      submission.attached = true;
    }
  }

  public static void exit(Submission submission, Throwable throwable) {
    if (submission == null) {
      return;
    }
    if (submission.previous == null) {
      PENDING.remove();
    } else {
      PENDING.set(submission.previous);
    }
    // Immediate execution has no task holder; failed submissions retain no ownership either.
    if (submission.state != null && (!submission.attached || throwable != null)) {
      submission.state.closeContinuation();
    }
  }

  public static final class Submission {
    private final Submission previous;
    private final State state;
    private boolean attached;

    private Submission(Submission previous, State state) {
      this.previous = previous;
      this.state = state;
    }
  }
}
