package testdog.trace.instrumentation.okhttp43;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_CODE_COVERAGE_LINE_PROBES_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.internal.concurrent.Task;
import okhttp3.internal.concurrent.TaskQueue;
import okhttp3.internal.concurrent.TaskRunner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Each run of an OkHttp task belongs to the coverage owner of the code that scheduled it, and the
 * code that the runner's loop runs between tasks belongs to no test. Forked because the line-probe
 * switch is read once per process and task owners stay enabled for the rest of it. Outside {@code
 * datadog.trace}, whose classes the agent never transforms, so that the test's tasks get the
 * advice.
 */
@WithConfig(key = CIVISIBILITY_ENABLED, value = "true")
@WithConfig(key = CIVISIBILITY_CODE_COVERAGE_LINE_PROBES_ENABLED, value = "true")
class TaskRunnerOwnerForkedTest extends AbstractInstrumentationTest {

  private static final long TIMEOUT_SECONDS = 20;

  private static TaskRunner taskRunner;

  @BeforeAll
  static void startTaskRunner() {
    TaskOwner.enable();
    taskRunner = new TaskRunner(new TaskRunner.RealBackend(TaskRunnerOwnerForkedTest::newDaemon));
  }

  @Test
  void aTaskRunsForTheOwnerOfTheCodeThatScheduledIt() {
    assertTrue(TaskOwner.isEnabled());
    TaskQueue queue = taskRunner.newQueue();
    RecordingTask task = new RecordingTask(-1L);
    TestWindow window = new TestWindow();
    try {
      TaskOwner scheduler = ProbeRecorder.taskOwner();
      queue.schedule(task, 0L);
      assertSame(scheduler, task.ownerOfNextRun());
    } finally {
      window.closeWindow();
    }

    RecordingTask afterTheWindow = new RecordingTask(-1L);
    queue.schedule(afterTheWindow, 0L);
    assertSame(TaskOwner.SHARED, afterTheWindow.ownerOfNextRun());
  }

  @Test
  void aTaskThatARunningTaskSchedulesTakesTheOwnerOfThatTask() {
    TaskQueue queue = taskRunner.newQueue();
    RecordingTask scheduled = new RecordingTask(-1L);
    RecordingTask scheduling =
        new RecordingTask(-1L) {
          @Override
          void beforeReturning(int run) {
            queue.schedule(scheduled, 0L);
          }
        };
    TestWindow window = new TestWindow();
    try {
      TaskOwner scheduler = ProbeRecorder.taskOwner();
      queue.schedule(scheduling, 0L);
      assertSame(scheduler, scheduling.ownerOfNextRun());
      assertSame(scheduler, scheduled.ownerOfNextRun());
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void theRunnerSchedulingATaskAgainKeepsItsOwner() {
    TaskQueue queue = taskRunner.newQueue();
    RecordingTask task = new RecordingTask(0L, 0L, -1L);
    TestWindow window = new TestWindow();
    try {
      TaskOwner scheduler = ProbeRecorder.taskOwner();
      queue.schedule(task, 0L);
      assertSame(scheduler, task.ownerOfNextRun());
      assertSame(scheduler, task.ownerOfNextRun());
      assertSame(scheduler, task.ownerOfNextRun());
    } finally {
      window.closeWindow();
    }
  }

  @Test
  void aWindowClosedBeforeTheRunnerSchedulesATaskAgainCreditsNothing() {
    TaskQueue queue = taskRunner.newQueue();
    CountDownLatch gateStarted = new CountDownLatch(1);
    CountDownLatch windowClosed = new CountDownLatch(1);
    // the queue runs one task at a time, so the second run waits for this one
    Task gate =
        new Task("gate", true) {
          @Override
          public long runOnce() {
            gateStarted.countDown();
            await(windowClosed);
            return -1L;
          }
        };
    RecordingTask task =
        new RecordingTask(1L, -1L) {
          @Override
          void beforeReturning(int run) {
            if (run == 1) {
              queue.schedule(gate, 0L);
            }
          }
        };
    TestWindow window = new TestWindow();
    try {
      TaskOwner scheduler = ProbeRecorder.taskOwner();
      queue.schedule(task, 0L);
      assertSame(scheduler, task.ownerOfNextRun());
      await(gateStarted);
    } finally {
      window.closeWindow();
      windowClosed.countDown();
    }

    assertSame(TaskOwner.SHARED, task.ownerOfNextRun());
  }

  @Test
  void aCallerSchedulingATaskFromAnotherWindowTakesThatWindow() {
    TaskQueue queue = taskRunner.newQueue();
    RecordingTask task = new RecordingTask(HOURS.toNanos(1), -1L);
    TestWindow first = new TestWindow();
    try {
      TaskOwner firstOwner = ProbeRecorder.taskOwner();
      queue.schedule(task, 0L);
      assertSame(firstOwner, task.ownerOfNextRun());

      TestWindow second = new TestWindow();
      try {
        TaskOwner secondOwner = ProbeRecorder.taskOwner();
        queue.schedule(task, 0L);
        assertSame(secondOwner, task.ownerOfNextRun());
      } finally {
        second.closeWindow();
      }
    } finally {
      first.closeWindow();
    }
  }

  @Test
  void aRunReturningMinusOneClearsTheOwner() throws InterruptedException {
    TaskQueue queue = taskRunner.newQueue();
    RecordingTask task = new RecordingTask(-1L);
    CountDownLatch firstRunDone = new CountDownLatch(1);
    // created before the window opens, so it is handed none
    Thread direct =
        new Thread(() -> {
          await(firstRunDone);
          task.runOnce();
        });
    direct.start();
    TestWindow window = new TestWindow();
    try {
      TaskOwner scheduler = ProbeRecorder.taskOwner();
      queue.schedule(task, 0L);
      assertSame(scheduler, task.ownerOfNextRun());
      assertTrue(queue.idleLatch().await(TIMEOUT_SECONDS, SECONDS));
      firstRunDone.countDown();
      // the window is still open, but the task no longer has its owner
      assertSame(TaskOwner.SHARED, task.ownerOfNextRun());
    } finally {
      window.closeWindow();
      direct.join();
    }
  }

  @Test
  void aRunThatThrowsGivesTheThreadBackItsOwnerAndEndsTheTask() throws InterruptedException {
    TaskQueue queue = taskRunner.newQueue();
    RecordingTask task =
        new RecordingTask(-1L) {
          @Override
          void beforeReturning(int run) {
            throw new IllegalStateException("run " + run + " fails");
          }
        };
    CountDownLatch scheduled = new CountDownLatch(1);
    AtomicReference<TaskOwner> ownerAfterTheRun = new AtomicReference<>();
    // created before the window opens, so it is handed none
    Thread direct =
        new Thread(() -> {
          await(scheduled);
          runExpectingFailure(task);
          ownerAfterTheRun.set(ProbeRecorder.taskOwner());
          runExpectingFailure(task);
        });
    direct.start();
    TestWindow window = new TestWindow();
    try {
      TaskOwner scheduler = ProbeRecorder.taskOwner();
      // scheduled for later, so that only the thread runs it
      queue.schedule(task, HOURS.toNanos(1));
      scheduled.countDown();
      assertSame(scheduler, task.ownerOfNextRun());
      assertSame(TaskOwner.SHARED, task.ownerOfNextRun());
      direct.join();
      assertSame(TaskOwner.SHARED, ownerAfterTheRun.get());
    } finally {
      queue.cancelAll();
      window.closeWindow();
    }
  }

  /**
   * A test whose schedule starts the loop, on a thread that the test creates and in the test's
   * context, gets none of the code that the loop runs between tasks, nor the tasks that other code
   * scheduled.
   */
  @Test
  void aLoopThatATestStartsRunsForNoTestBetweenTasks() throws InterruptedException {
    AgentSpan testSpan = tracer.startSpan("test", "test");
    try {
      assertTheLoopRunsForNoTest(new LoopBackend(TaskRunnerOwnerForkedTest::startDaemon, testSpan));
    } finally {
      testSpan.finish();
    }
  }

  /**
   * A loop that the backend submits to an executor runs for no test between tasks, although the
   * submission carries the owner of the test whose schedule started the loop.
   */
  @Test
  void aLoopSubmittedToAnExecutorRunsForNoTestBetweenTasks() throws InterruptedException {
    ExecutorService executor = Executors.newCachedThreadPool(TaskRunnerOwnerForkedTest::newDaemon);
    try {
      assertTheLoopRunsForNoTest(new LoopBackend(executor, null));
    } finally {
      executor.shutdownNow();
    }
  }

  private static void assertTheLoopRunsForNoTest(LoopBackend backend) throws InterruptedException {
    TaskQueue queue = new TaskRunner(backend).newQueue();
    RecordingTask otherTestTask = new RecordingTask(-1L);
    RecordingTask noTestTask = new RecordingTask(-1L);
    CountDownLatch otherTestMayStart = new CountDownLatch(1);
    CountDownLatch noTestMayStart = new CountDownLatch(1);
    AtomicReference<TaskOwner> otherTestOwner = new AtomicReference<>();
    AtomicReference<TaskOwner> otherTestTaskOwner = new AtomicReference<>();
    // created before the windows open, so they are handed none
    Thread otherTest =
        new Thread(() -> {
          await(otherTestMayStart);
          TestWindow window = new TestWindow();
          try {
            otherTestOwner.set(ProbeRecorder.taskOwner());
            queue.schedule(otherTestTask, 0L);
            otherTestTaskOwner.set(otherTestTask.ownerOfNextRun());
          } finally {
            window.closeWindow();
          }
        });
    Thread noTest =
        new Thread(() -> {
          await(noTestMayStart);
          queue.schedule(noTestTask, 0L);
        });
    otherTest.start();
    noTest.start();
    TestWindow window = new TestWindow();
    backend.bindTraceOfItsSpan(window);
    try {
      TaskOwner testOwner = ProbeRecorder.taskOwner();
      RecordingTask testTask = new RecordingTask(-1L);
      // the first schedule starts the loop
      queue.schedule(testTask, 0L);
      assertSame(testOwner, testTask.ownerOfNextRun());

      otherTestMayStart.countDown();
      otherTest.join();
      assertNotSame(testOwner, otherTestOwner.get());
      assertSame(otherTestOwner.get(), otherTestTaskOwner.get());

      noTestMayStart.countDown();
      noTest.join();
      assertSame(TaskOwner.SHARED, noTestTask.ownerOfNextRun());
      assertTrue(queue.idleLatch().await(TIMEOUT_SECONDS, SECONDS));
    } finally {
      window.closeWindow();
    }

    List<Optional<TaskOwner>> ownersBetweenTasks = backend.ownersBetweenTasks();
    assertFalse(ownersBetweenTasks.isEmpty());
    for (Optional<TaskOwner> owner : ownersBetweenTasks) {
      assertSame(TaskOwner.SHARED, owner.orElse(null));
    }
  }

  /**
   * Runs the runner's loop through a launcher, in the context of a span if there is one, as when a
   * test's scope leaks into the loop. Records the owner of the code that the loop runs between
   * tasks, which reads the time while it looks for the next task. It holds the span, so that no
   * method of the test class has a bootstrap type in its signature.
   */
  private static final class LoopBackend implements TaskRunner.Backend {
    private final Executor launcher;
    private final AgentSpan context;
    private final ThreadLocal<Boolean> inLoop = new ThreadLocal<>();
    private final BlockingQueue<Optional<TaskOwner>> ownersBetweenTasks =
        new LinkedBlockingQueue<>();

    /**
     * @param context the span that the loop runs in, or null for none
     */
    LoopBackend(Executor launcher, AgentSpan context) {
      this.launcher = launcher;
      this.context = context;
    }

    List<Optional<TaskOwner>> ownersBetweenTasks() {
      List<Optional<TaskOwner>> owners = new ArrayList<>();
      ownersBetweenTasks.drainTo(owners);
      return owners;
    }

    /** Makes the window the test window of its span's trace, if it has a span. */
    void bindTraceOfItsSpan(TestWindow window) {
      if (context != null) {
        window.bindTraceOf(context);
      }
    }

    @Override
    public void beforeTask(TaskRunner taskRunner) {}

    @Override
    public long nanoTime() {
      if (inLoop.get() != null) {
        ownersBetweenTasks.add(Optional.ofNullable(ProbeRecorder.taskOwner()));
      }
      return System.nanoTime();
    }

    @Override
    public void coordinatorNotify(TaskRunner taskRunner) {
      taskRunner.notify();
    }

    @Override
    public void coordinatorWait(TaskRunner taskRunner, long nanos) {
      long millis = nanos / 1_000_000L;
      try {
        taskRunner.wait(millis, (int) (nanos - millis * 1_000_000L));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    @Override
    public void execute(Runnable loop) {
      launcher.execute(() -> runLoop(loop));
    }

    private void runLoop(Runnable loop) {
      inLoop.set(Boolean.TRUE);
      try {
        if (context == null) {
          loop.run();
        } else {
          try (ContextScope scope = activateSpan(context)) {
            loop.run();
          }
        }
      } finally {
        inLoop.remove();
      }
    }
  }

  /** A task that records the coverage owner of each of its runs. */
  private static class RecordingTask extends Task {
    private final BlockingQueue<Optional<TaskOwner>> owners = new LinkedBlockingQueue<>();
    private final long[] delays;
    private int runs;

    /**
     * @param delays what each run returns: the delay before the runner runs the task again, or -1
     */
    RecordingTask(long... delays) {
      super("recording", true);
      this.delays = delays;
    }

    @Override
    public final long runOnce() {
      owners.add(Optional.ofNullable(ProbeRecorder.taskOwner()));
      int run = ++runs;
      beforeReturning(run);
      return delays[Math.min(run, delays.length) - 1];
    }

    /** Called at the end of each run, numbered from one. */
    void beforeReturning(int run) {}

    TaskOwner ownerOfNextRun() {
      Optional<TaskOwner> owner;
      try {
        owner = owners.poll(TIMEOUT_SECONDS, SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      assertNotNull(owner, "the task did not run");
      return owner.orElse(null);
    }
  }

  private static void runExpectingFailure(Task task) {
    try {
      task.runOnce();
    } catch (IllegalStateException expected) {
      // the run failed as the task says
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(TIMEOUT_SECONDS, SECONDS)) {
        throw new IllegalStateException("timed out");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void startDaemon(Runnable runnable) {
    newDaemon(runnable).start();
  }

  private static Thread newDaemon(Runnable runnable) {
    Thread thread = new Thread(runnable, "okhttp-task-runner");
    thread.setDaemon(true);
    return thread;
  }
}
