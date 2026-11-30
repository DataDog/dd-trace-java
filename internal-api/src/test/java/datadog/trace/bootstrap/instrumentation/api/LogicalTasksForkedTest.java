package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTasksForkedTest {
  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTasks engine = new LogicalTasks(sink, 1.0, 2000, SECONDS.toNanos(60));
  private final LogicalTraceState trace =
      new LogicalTraceState(sink, 42L, System.nanoTime() + SECONDS.toNanos(60), 2000, 10L);

  @AfterEach
  void uninstall() {
    LogicalTasks.uninstall(engine);
    trace.emitRoot(7L, "op", 0, 50L); // finishes this test's trace: no sampled trace stays live
  }

  @Test
  void installedEngineIsActiveUntilUninstalled() {
    assertTrue(LogicalTasks.CONFIGURED);
    assertNull(LogicalTasks.active());
    assertSame(LogicalTaskApi.NOOP, LogicalTasks.api());

    LogicalTasks.install(engine);
    LogicalTasks.uninstall(new LogicalTasks(sink, 1.0, 2000, 1));

    assertSame(engine, LogicalTasks.active(), "only the installed engine uninstalls itself");
    assertSame(engine, LogicalTasks.api());
    LogicalTasks.uninstall(engine);
    assertNull(LogicalTasks.active());
  }

  @Test
  void continuationHooksActOnTheCarriedTask() {
    Holder described = new Holder(LogicalTask.pendingChild(trace.rootTask(), 11L));
    Holder inlined = new Holder(LogicalTask.pendingChild(trace.rootTask(), 12L));
    ContextContinuation plain = new Holder(null);

    LogicalTasks.describe(described, new Object());
    LogicalTasks.inline(inlined);
    LogicalTasks.inline(plain);
    LogicalTasks.describe(plain, new Object());

    assertEquals(2, LogicalTasks.taskIdOf(described));
    assertEquals(LogicalTraceState.ROOT_TASK_ID, LogicalTasks.taskIdOf(inlined));
    assertTrue(inlined.task.isInline());
    assertEquals(0, LogicalTasks.taskIdOf(plain));
    assertEquals(0, LogicalTasks.taskIdOf(NoopContinuation.INSTANCE));
    assertEquals(1, sink.edges.size(), "only the described task is recorded");
  }

  @Test
  void taskContextOnlyReplacesTheContextOfHolders() {
    Holder holder = new Holder(LogicalTask.pendingChild(trace.rootTask(), 11L));
    Context fallback = Context.root();

    assertSame(holder.taskContext, LogicalTasks.taskContext(holder, new Object(), fallback));
    assertEquals(2, holder.task.id(), "the task is named after the object before it runs");
    assertSame(fallback, LogicalTasks.taskContext(NoopContinuation.INSTANCE, null, fallback));
  }

  @Test
  void mountHooksReachTheBoundThreadHooksOfTheActiveEngine() {
    List<String> calls = new ArrayList<>();
    LogicalTasks.onMount();
    engine.bindThreadHooks(
        new LogicalTasks.ThreadHooks() {
          @Override
          public void onMount() {
            calls.add("mount");
          }

          @Override
          public void onUnmount() {
            calls.add("unmount");
          }

          @Override
          public LogicalTask completingTask(LogicalTraceState trace) {
            return null;
          }

          @Override
          public LogicalTask beginWait() {
            calls.add("beginWait");
            return null;
          }

          @Override
          public void endWait(LogicalTask waiting) {
            calls.add("endWait");
          }
        });
    LogicalTasks.onMount();
    LogicalTasks.install(engine);

    LogicalTasks.onUnmount();
    LogicalTasks.onMount();

    assertEquals(asList("unmount", "mount"), calls);
  }

  @Test
  void waitHooksReachTheBoundThreadHooksOnlyWhileASampledTraceIsLive() {
    List<String> calls = new ArrayList<>();
    LogicalTask waiting = trace.rootTask();
    engine.bindThreadHooks(
        new LogicalTasks.ThreadHooks() {
          @Override
          public void onMount() {}

          @Override
          public void onUnmount() {}

          @Override
          public LogicalTask completingTask(LogicalTraceState trace) {
            return null;
          }

          @Override
          public LogicalTask beginWait() {
            calls.add("beginWait");
            return waiting;
          }

          @Override
          public void endWait(LogicalTask ended) {
            calls.add(ended == waiting ? "endWait" : "endWait(other)");
          }
        });
    LogicalTasks.install(engine);
    assertTrue(LogicalTasks.hasLiveTraces(), "the trace of this test is live");

    assertSame(waiting, LogicalTasks.beginWait());
    LogicalTasks.endWait(waiting);
    trace.emitRoot(7L, "op", 0, 50L);
    assertEquals(0, LogicalTasks.liveTraces());
    assertNull(LogicalTasks.beginWait(), "no live trace: the hooks are not reached");

    assertEquals(asList("beginWait", "endWait"), calls);
  }

  @Test
  void sampledTaskGateNeedsALiveTraceAndACountedSlotOfTheCallingThread() {
    int slot = LogicalTasks.currentThreadSlot();
    assertTrue(LogicalTasks.hasLiveTraces(), "the trace of this test is live");
    assertEquals(0, LogicalTasks.sampledThreadsIn(slot));
    assertFalse(LogicalTasks.mayRunSampledTask(), "live trace elsewhere, nothing counted here");

    LogicalTasks.enterSampledThread(slot);
    assertTrue(LogicalTasks.mayRunSampledTask());
    LogicalTasks.enterSampledThread(slot); // a second stack of a thread sharing the slot
    LogicalTasks.exitSampledThread(slot);
    assertTrue(LogicalTasks.mayRunSampledTask(), "the slot still counts one stack");
    LogicalTasks.exitSampledThread(slot);
    assertFalse(LogicalTasks.mayRunSampledTask());
    assertEquals(0, LogicalTasks.sampledThreadsIn(slot));

    LogicalTasks.enterSampledThread(slot);
    trace.emitRoot(7L, "op", 0, 50L);
    try {
      assertFalse(LogicalTasks.mayRunSampledTask(), "no live trace: the slot is not read");
    } finally {
      LogicalTasks.exitSampledThread(slot);
    }
  }

  @Test
  void sequentialThreadIdsGetDistinctSlots() {
    Set<Integer> slots = new HashSet<>();
    for (long id = 1; id <= 1024; id++) {
      int slot = LogicalTasks.slotOf(id);
      assertTrue(slot >= 0 && slot < LogicalTasks.SAMPLED_THREAD_SLOTS);
      slots.add(slot);
    }
    assertEquals(1024, slots.size());
    assertEquals(
        LogicalTasks.slotOf(Thread.currentThread().getId()), LogicalTasks.currentThreadSlot());
  }

  @Test
  void currentTaskLookupsAreCountedOnlyWhileTheSeamIsSet() {
    AtomicInteger lookups = new AtomicInteger();
    LogicalTasks.countCurrentTaskLookups(lookups);
    try {
      assertNull(LogicalTasks.currentTask());
      assertEquals(0, engine.currentTaskId());
    } finally {
      LogicalTasks.countCurrentTaskLookups(null);
    }
    assertNull(LogicalTasks.currentTask());

    assertEquals(2, lookups.get());
  }

  @Test
  void logicalTaskOfReturnsTheCarriedTask() {
    Holder holder = new Holder(LogicalTask.pendingChild(trace.rootTask(), 11L));

    assertSame(holder.task, LogicalTasks.logicalTaskOf(holder));
    assertNull(LogicalTasks.logicalTaskOf(NoopContinuation.INSTANCE));
    assertNull(LogicalTasks.logicalTaskOf(null));
  }

  @Test
  void readinessHooksActOnTheCarriedTask() {
    Holder deferred = new Holder(LogicalTask.pendingChild(trace.rootTask(), 11L));
    Holder claimedElsewhere = new Holder(LogicalTask.pendingChild(trace.rootTask(), 12L));

    LogicalTasks.deferReady(deferred);
    LogicalTasks.deferReady(NoopContinuation.INSTANCE);
    assertSame(NoopScope.INSTANCE, LogicalTasks.resumeForDispatch(claimedElsewhere, false));
    assertFalse(deferred.task.readyKnown());
    assertEquals(12L, claimedElsewhere.task.readyTicks(), "only a dispatching call stamps it");

    LogicalTasks.resumeForDispatch(deferred, true);
    assertTrue(deferred.task.readyKnown());
    assertEquals(sink.ticks.get(), deferred.task.readyTicks());
    assertEquals(1, deferred.dispatches);
    assertEquals(1, claimedElsewhere.dispatches);
  }

  @Test
  void spanWithoutContextIsNotSampled() {
    AgentSpan span = mock(AgentSpan.class);

    assertNull(LogicalTasks.traceOf(Context.root().with(SPAN_KEY, span)));
    try (ContextScope ignored = Context.root().with(SPAN_KEY, span).attach()) {
      assertEquals(0, engine.currentTaskId());
    }
  }

  @Test
  void rootAnchorWithoutOperationNameHasAnEmptyType() {
    engine.onRootFinished(trace, 7L, null);

    assertEquals("", sink.tasks.get(0)[3]);
  }

  private static List<String> asList(String... values) {
    List<String> list = new ArrayList<>();
    for (String value : values) {
      list.add(value);
    }
    return list;
  }

  private static final class Holder implements ContextContinuation, LogicalTask.Holder {
    final LogicalTask task;
    final Context taskContext;
    int dispatches;

    Holder(LogicalTask task) {
      this.task = task;
      this.taskContext =
          task != null ? Context.root().with(LogicalTask.CONTEXT_KEY, task) : Context.root();
    }

    @Override
    public LogicalTask logicalTask() {
      return task;
    }

    @Override
    public Context taskContext() {
      task.resolve("fallback");
      return taskContext;
    }

    @Override
    public ContextScope resumeForDispatch() {
      dispatches++;
      return NoopScope.INSTANCE;
    }

    @Override
    public ContextScope resume() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Context context() {
      return Context.root();
    }

    @Override
    public ContextContinuation hold() {
      return this;
    }

    @Override
    public void release() {}
  }
}
