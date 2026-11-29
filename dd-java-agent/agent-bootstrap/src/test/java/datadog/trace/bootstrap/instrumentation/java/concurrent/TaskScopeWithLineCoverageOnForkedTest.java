package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_CODE_COVERAGE_LINE_PROBES_ENABLED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.instrumentation.java.concurrent.FakeContinuation.FakeScope;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * With line coverage on, a task runs for the coverage owner its submission took, even with no
 * context. Forked because the line-probe switch is read once per process.
 */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = CIVISIBILITY_CODE_COVERAGE_LINE_PROBES_ENABLED, value = "true")
class TaskScopeWithLineCoverageOnForkedTest {

  private final MapContextStore<Runnable, State> states = new MapContextStore<>();
  private final Runnable task = () -> {};
  private TaskThread thread;

  @BeforeAll
  static void enableTaskOwners() {
    TaskOwner.enable();
  }

  @BeforeEach
  void startThread() {
    assertTrue(TaskOwner.isEnabled());
    // created before any window opens, so it is handed none
    thread = new TaskThread();
  }

  @AfterEach
  void stopThread() {
    thread.stop();
  }

  @Test
  void aTaskSubmittedWithNoContextRunsForTheOwnerOfTheSubmittingCode() {
    TestWindow window = new TestWindow();
    try {
      TaskOwner submitter = ProbeRecorder.taskOwner();
      AdviceUtils.capture(states, task);
      State state = states.get(task);
      assertNotNull(state);
      assertNull(state.getAndResetContinuation());

      assertSame(submitter, thread.call(this::ownerWhileTheTaskRuns));
      assertSame(TaskOwner.SHARED, thread.call(ProbeRecorder::taskOwner));
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void aRunTakesTheOwnerSoThatALaterRunOfTheSameTaskDoesNotReuseIt() {
    TestWindow window = new TestWindow();
    try {
      TaskOwner submitter = ProbeRecorder.taskOwner();
      AdviceUtils.capture(states, task);

      assertSame(submitter, thread.call(this::ownerWhileTheTaskRuns));
      assertSame(TaskOwner.SHARED, thread.call(this::ownerWhileTheTaskRuns));
      assertNull(AdviceUtils.startTaskScope(states, task));
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void aLaterSubmissionReplacesTheOwner() {
    TestWindow first = new TestWindow();
    try {
      AdviceUtils.capture(states, task);
      TestWindow second = new TestWindow();
      try {
        TaskOwner secondOwner = ProbeRecorder.taskOwner();
        AdviceUtils.capture(states, task);

        assertSame(secondOwner, thread.call(this::ownerWhileTheTaskRuns));
      } finally {
        second.closeWindow();
      }
    } finally {
      first.closeWindow();
    }
  }

  @Test
  void cancellingATaskDropsItsOwner() {
    TestWindow window = new TestWindow();
    try {
      AdviceUtils.capture(states, task);
      AdviceUtils.cancelTask(states, task);

      assertNull(AdviceUtils.startTaskScope(states, task));
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void aTaskWhoseWindowClosedRunsForShared() {
    TestWindow window = new TestWindow();
    try {
      AdviceUtils.capture(states, task);
    } finally {
      window.closeWindow();
    }

    assertSame(TaskOwner.SHARED, thread.call(this::ownerWhileTheTaskRuns));
  }

  @Test
  void theTaskScopeClosesTheScopeOfTheContext() {
    TestWindow window = new TestWindow();
    try {
      TaskOwner submitter = ProbeRecorder.taskOwner();
      State state = State.FACTORY.create();
      FakeScope contextScope = new FakeScope(null);
      assertTrue(state.setOrCancelContinuation(new FakeContinuation(contextScope)));
      state.captureCoverageOwner();

      assertSame(
          submitter,
          thread.call(() -> {
            ContextScope scope = AdviceUtils.startTaskScope(state);
            assertNotSame(contextScope, scope);
            assertSame(contextScope.context(), scope.context());
            try {
              return ProbeRecorder.taskOwner();
            } finally {
              scope.close();
            }
          }));
      assertTrue(contextScope.closed);
      assertSame(TaskOwner.SHARED, thread.call(ProbeRecorder::taskOwner));
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void theThreadGetsBackItsOwnerWhenClosingTheScopeOfTheContextFails() {
    TestWindow outer = new TestWindow();
    try {
      TaskOwner outerOwner = ProbeRecorder.taskOwner();
      TestWindow inner = new TestWindow();
      try {
        TaskOwner innerOwner = ProbeRecorder.taskOwner();
        State state = State.FACTORY.create();
        IllegalStateException failure = new IllegalStateException("closing fails");
        assertTrue(state.setOrCancelContinuation(new FakeContinuation(new FakeScope(failure))));
        state.captureCoverageOwner();
        AtomicReference<TaskOwner> ownerAfterTheFailure = new AtomicReference<>();

        thread.call(() -> {
          // the task runs inside another task, which the outer window's code submitted
          TaskOwner previous = ProbeRecorder.startTask(outerOwner);
          try {
            ContextScope scope = AdviceUtils.startTaskScope(state);
            assertSame(innerOwner, ProbeRecorder.taskOwner());
            assertSame(failure, assertThrows(IllegalStateException.class, scope::close));
            ownerAfterTheFailure.set(ProbeRecorder.taskOwner());
          } finally {
            ProbeRecorder.endTask(previous);
          }
          return null;
        });

        assertSame(outerOwner, ownerAfterTheFailure.get());
      } finally {
        inner.closeWindow();
      }
    } finally {
      outer.closeWindow();
    }
  }

  @Test
  void aWrappedTaskSubmittedWithNoContextRunsForTheOwnerOfTheSubmittingCode() {
    AtomicReference<TaskOwner> ownerWhileRunning = new AtomicReference<>();
    Runnable recording = () -> ownerWhileRunning.set(ProbeRecorder.taskOwner());
    TestWindow window = new TestWindow();
    try {
      TaskOwner submitter = ProbeRecorder.taskOwner();
      Runnable wrapped = Wrapper.wrap(recording);
      assertNotSame(recording, wrapped);

      thread.call(() -> {
        wrapped.run();
        return null;
      });

      assertSame(submitter, ownerWhileRunning.get());
      assertSame(TaskOwner.SHARED, thread.call(ProbeRecorder::taskOwner));
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void anExecutorSubmissionWithNoContextKeepsAStateForTheOwner() {
    TestWindow window = new TestWindow();
    try {
      TaskOwner submitter = ProbeRecorder.taskOwner();
      assertTrue(ExecutorInstrumentationUtils.shouldAttachStateToTask(task, Context.root()));
      State state = ExecutorInstrumentationUtils.setupState(states, task, Context.root());
      assertNull(state.getAndResetContinuation());

      assertSame(submitter, thread.call(this::ownerWhileTheTaskRuns));
    } finally {
      window.closeWindow();
    }
  }

  /** Runs the task as an executor integration does: the owner of the code while it runs. */
  private TaskOwner ownerWhileTheTaskRuns() {
    ContextScope scope = AdviceUtils.startTaskScope(states, task);
    try {
      return ProbeRecorder.taskOwner();
    } finally {
      AdviceUtils.endTaskScope(scope);
    }
  }

  /** A thread that runs the code that a test gives it, one call at a time. */
  private static final class TaskThread {
    private final SynchronousQueue<FutureTask<?>> calls = new SynchronousQueue<>();
    private final Thread thread = new Thread(this::serve, "task-thread");

    TaskThread() {
      thread.setDaemon(true);
      thread.start();
    }

    <T> T call(Callable<T> code) {
      FutureTask<T> call = new FutureTask<>(code);
      try {
        calls.put(call);
        return call.get(30, SECONDS);
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    }

    void stop() {
      thread.interrupt();
    }

    private void serve() {
      try {
        while (true) {
          calls.take().run();
        }
      } catch (InterruptedException e) {
        // stopped
      }
    }
  }
}
