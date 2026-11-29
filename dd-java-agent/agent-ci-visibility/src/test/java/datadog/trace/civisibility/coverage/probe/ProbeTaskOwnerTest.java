package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.referenceLinesOfEachWorker;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.run;
import static datadog.trace.civisibility.coverage.probe.TestWindow.sharedLines;
import static datadog.trace.civisibility.coverage.probe.TestWindow.union;
import static datadog.trace.test.util.GCUtils.awaitGC;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.ProbeScopeListener;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A task runs for the owner that its submission took: the window of the code that submitted it
 * while that window is open, and Shared otherwise, whatever the context of the thread that runs it.
 * A thread with a window open keeps its window, and once a task ends, the thread runs for the owner
 * it had before.
 */
@ExtendWith(NoDroppedEntries.class)
class ProbeTaskOwnerTest {

  /** Reference lines of each worker run alone. */
  private static final List<Map<String, BitSet>> WORKER_LINES = new ArrayList<>();

  private static AgentTracer.TracerAPI original;
  private static CoreTracer tracer;

  private FixtureLoader loader;
  private TaskThread thread;

  @BeforeAll
  static void setUp() {
    WORKER_LINES.addAll(referenceLinesOfEachWorker());
    original = AgentTracer.get();
    tracer = CoreTracer.builder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    new ProbeScopeListener().withTracer(tracer);
  }

  @AfterAll
  static void tearDown() {
    AgentTracer.forceRegister(original);
    tracer.close();
  }

  @BeforeEach
  void startThread() {
    loader = new FixtureLoader(null, FIXTURES);
    // created before any window opens, so it is handed none
    thread = new TaskThread();
  }

  @AfterEach
  void stopThread() {
    thread.stop();
  }

  @Test
  void aTaskRunsForTheWindowOfTheCodeThatSubmittedIt() {
    TestWindow window = new TestWindow();
    Map<String, BitSet> lines;
    try {
      TaskOwner owner = ProbeRecorder.taskOwner();
      thread.run(() -> {
        runTask(owner, () -> run(loader, 0));
        // the code that runs around the task belongs to the thread's own owner
        run(loader, 1);
      });
    } finally {
      lines = window.closeAndCollect();
    }

    assertEquals(WORKER_LINES.get(0), lines);
    assertEquals(WORKER_LINES.get(1), sharedLines(loader));
  }

  @Test
  void aTaskThatNoWindowsCodeSubmittedRunsForSharedInATestsContext() {
    TestWindow window = new TestWindow();
    AgentSpan span = window.startTestSpan(tracer);
    Map<String, BitSet> lines;
    try {
      thread.run(() -> {
        try (ContextScope scope = tracer.activateSpan(span)) {
          runTask(TaskOwner.SHARED, () -> run(loader, 0));
          // once the task ends, the context's window owns the code again
          run(loader, 1);
        }
      });
    } finally {
      span.finish();
      lines = window.closeAndCollect();
    }

    assertEquals(WORKER_LINES.get(1), lines);
    assertEquals(WORKER_LINES.get(0), sharedLines(loader));
  }

  @Test
  void aTaskWhoseWindowClosedRunsForSharedRatherThanForTheContext() {
    TestWindow submitter = new TestWindow();
    TaskOwner owner;
    try {
      owner = ProbeRecorder.taskOwner();
    } finally {
      submitter.closeAndCollect();
    }
    TestWindow context = new TestWindow();
    AgentSpan span = context.startTestSpan(tracer);
    Map<String, BitSet> lines;
    try {
      thread.run(() -> {
        try (ContextScope scope = tracer.activateSpan(span)) {
          runTask(owner, () -> run(loader, 0));
        }
      });
    } finally {
      span.finish();
      lines = context.closeAndCollect();
    }

    assertTrue(lines.isEmpty());
    assertEquals(WORKER_LINES.get(0), sharedLines(loader));
  }

  @Test
  void aTaskThatATaskRunsRunsForItsOwnWindow() {
    TestWindow outer = new TestWindow();
    TaskOwner outerOwner = ProbeRecorder.taskOwner();
    TestWindow inner = new TestWindow();
    TaskOwner innerOwner = ProbeRecorder.taskOwner();
    Map<String, BitSet> innerLines;
    Map<String, BitSet> outerLines;
    try {
      thread.run(() ->
          runTask(
              outerOwner,
              () -> {
                run(loader, 0);
                runTask(innerOwner, () -> run(loader, 1));
                run(loader, 2);
              }));
    } finally {
      innerLines = inner.closeAndCollect();
      outerLines = outer.closeAndCollect();
    }

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(2)), outerLines);
    assertEquals(WORKER_LINES.get(1), innerLines);
    assertTrue(sharedLines(loader).isEmpty());
  }

  @Test
  void aThreadWithAWindowOpenRunsATaskForThatWindow() {
    TestWindow submitter = new TestWindow();
    AtomicReference<Map<String, BitSet>> ownLines = new AtomicReference<>();
    Map<String, BitSet> submitterLines;
    try {
      TaskOwner owner = ProbeRecorder.taskOwner();
      thread.run(() -> {
        TestWindow own = new TestWindow();
        try {
          runTask(owner, () -> run(loader, 0));
        } finally {
          ownLines.set(own.closeAndCollect());
        }
      });
    } finally {
      submitterLines = submitter.closeAndCollect();
    }

    assertEquals(WORKER_LINES.get(0), ownLines.get());
    assertTrue(submitterLines.isEmpty());
    assertTrue(sharedLines(loader).isEmpty());
  }

  @Test
  void anOwnerThatATaskKeepsHoldsNoClosedWindow() throws InterruptedException {
    TestWindow window = new TestWindow();
    TaskOwner owner;
    try {
      owner = ProbeRecorder.taskOwner();
    } finally {
      window.closeAndCollect();
    }
    WeakReference<TestWindow> closed = new WeakReference<>(window);
    window = null;
    awaitGC(closed, 30, SECONDS);

    // the owner outlives its window, and the task runs for Shared
    thread.run(() -> runTask(owner, () -> run(loader, 0)));
    assertEquals(WORKER_LINES.get(0), sharedLines(loader));
  }

  /** Runs code as a task that was submitted with {@code owner}, as an executor integration does. */
  private static void runTask(TaskOwner owner, Runnable code) {
    TaskOwner previous = ProbeRecorder.startTask(owner);
    try {
      code.run();
    } finally {
      ProbeRecorder.endTask(previous);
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

    void run(Runnable code) {
      FutureTask<Void> call = new FutureTask<>(code, null);
      try {
        calls.put(call);
        call.get(30, SECONDS);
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
