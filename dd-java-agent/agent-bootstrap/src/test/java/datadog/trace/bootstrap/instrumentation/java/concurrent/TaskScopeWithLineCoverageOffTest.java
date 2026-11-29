package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.instrumentation.java.concurrent.FakeContinuation.FakeScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** With line coverage off, the executor helpers return and keep what they did without it. */
class TaskScopeWithLineCoverageOffTest {

  @BeforeEach
  void lineCoverageIsOff() {
    assertFalse(TaskOwner.isEnabled());
  }

  @Test
  void aTaskScopeIsTheScopeThatTheContinuationResumes() {
    State state = State.FACTORY.create();
    FakeScope scope = new FakeScope(null);
    assertTrue(state.setOrCancelContinuation(new FakeContinuation(scope)));

    assertSame(scope, AdviceUtils.startTaskScope(state));
  }

  @Test
  void aTaskWithNoContinuationHasNoScope() {
    assertNull(AdviceUtils.startTaskScope(State.FACTORY.create()));
    assertNull(AdviceUtils.startTaskScope((State) null));
  }

  @Test
  void aSubmissionWithNoContextKeepsNoState() {
    MapContextStore<Runnable, State> states = new MapContextStore<>();
    Runnable task = () -> {};

    AdviceUtils.capture(states, task);

    assertNull(states.get(task));
    assertFalse(ExecutorInstrumentationUtils.shouldAttachStateToTask(task, Context.root()));
  }

  @Test
  void aTaskSubmittedWithNoContextIsNotWrapped() {
    Runnable task = () -> {};

    assertSame(task, Wrapper.wrap(task));
  }
}
