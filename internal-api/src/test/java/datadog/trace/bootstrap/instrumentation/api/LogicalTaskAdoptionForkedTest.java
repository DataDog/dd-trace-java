package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTaskAdoptionForkedTest {
  private static final long LRS = 42L;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTraceState trace = trace();

  private LogicalTraceState trace() {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + SECONDS.toNanos(60), 2000, 10L);
  }

  @AfterEach
  void finishTrace() {
    trace.emitRoot(7L, "op", 0, 50L); // no sampled trace stays live
  }

  @Test
  void adoptingTaskRunsAsTheInnerTaskWithoutAForkEdge() {
    LogicalTask inner = LogicalTask.pendingChild(trace.rootTask(), 11L);
    inner.describe(String.class);
    LogicalTask wrapper = LogicalTask.pendingChild(trace.rootTask(), 12L);

    assertTrue(wrapper.adopt(inner));
    wrapper.describe(Integer.class);
    wrapper.resolve("ignored");
    wrapper.inline();
    wrapper.emitSegment(5L, 20L, 30L);

    assertEquals(2, wrapper.id());
    assertSame(inner, wrapper.target());
    assertSame(inner, wrapper.recorded());
    assertFalse(wrapper.ownsSegments());
    assertFalse(wrapper.isInline());
    assertEquals(1, sink.edges.size(), "only the inner task's FORK edge");
    assertArrayEquals(new long[] {LRS, 1, 2, LogicalTaskSink.FORK}, sink.edges.get(0));
    assertTrue(sink.tasks.isEmpty(), "the adopting task emits no segment of its own");
  }

  @Test
  void adoptingAnAdoptingTaskTargetsItsInnerTask() {
    LogicalTask inner = LogicalTask.pendingChild(trace.rootTask(), 11L);
    inner.describe(String.class);
    LogicalTask runner = LogicalTask.pendingChild(trace.rootTask(), 12L);
    LogicalTask thread = LogicalTask.pendingChild(trace.rootTask(), 13L);

    assertTrue(runner.adopt(inner));
    assertTrue(thread.adopt(runner));

    assertSame(inner, thread.target());
    assertEquals(inner.id(), thread.id());
  }

  @Test
  void adoptedTaskThatIsStillPendingIsFollowedOnceRecorded() {
    LogicalTask inner = LogicalTask.pendingChild(trace.rootTask(), 11L);
    LogicalTask wrapper = LogicalTask.pendingChild(trace.rootTask(), 12L);

    assertTrue(wrapper.adopt(inner));
    assertEquals(0, wrapper.id());
    inner.resolve("inner");

    assertEquals(2, wrapper.id());
  }

  @Test
  void adoptIsRefusedForARecordedTaskItselfOrAnotherTrace() {
    LogicalTask inner = LogicalTask.pendingChild(trace.rootTask(), 11L);
    inner.describe(String.class);
    LogicalTask recorded = LogicalTask.pendingChild(trace.rootTask(), 12L);
    recorded.describe(Integer.class);
    LogicalTask self = LogicalTask.pendingChild(trace.rootTask(), 13L);
    LogicalTraceState other = trace();
    LogicalTask foreign = LogicalTask.pendingChild(other.rootTask(), 14L);

    assertFalse(recorded.adopt(inner), "a recorded task keeps its own id");
    assertFalse(self.adopt(self));
    assertFalse(foreign.adopt(inner), "a task of another trace");

    self.describe(Long.class);
    foreign.describe(Long.class);
    assertSame(self, self.target());
    assertEquals(4, self.id(), "a refused task is described as usual");
    assertEquals(2, foreign.id());
    other.emitRoot(8L, "op", 0, 60L);
  }

  @Test
  void adoptOrDescribeAdoptsTheInnerTaskOrNamesTheCarriedOne() {
    LogicalTask inner = LogicalTask.pendingChild(trace.rootTask(), 11L);
    inner.describe(String.class);
    Holder adopting = new Holder(LogicalTask.pendingChild(trace.rootTask(), 12L));
    Holder described = new Holder(LogicalTask.pendingChild(trace.rootTask(), 13L));
    Holder empty = new Holder(null);

    LogicalTasks.adoptOrDescribe(adopting, inner, new Object());
    LogicalTasks.adoptOrDescribe(described, null, new Object());
    LogicalTasks.adoptOrDescribe(empty, inner, new Object());
    LogicalTasks.adoptOrDescribe(NoopContinuation.INSTANCE, inner, new Object());

    assertSame(inner, adopting.task.target());
    assertEquals(3, described.task.id(), "no inner task: named after the object");
    assertEquals(2, sink.edges.size(), "FORK edges of the inner and the described task only");
  }

  @Test
  void taskContextAdoptsTheInnerTaskBeforeTheThreadRuns() {
    LogicalTask inner = LogicalTask.pendingChild(trace.rootTask(), 11L);
    inner.describe(String.class);
    Holder holder = new Holder(LogicalTask.pendingChild(trace.rootTask(), 12L));

    assertSame(
        holder.taskContext, LogicalTasks.taskContext(holder, new Object(), inner, Context.root()));
    assertSame(inner, holder.task.target());
    assertEquals(1, sink.edges.size(), "the thread forks no task of its own");
  }

  private static final class Holder implements ContextContinuation, LogicalTask.Holder {
    final LogicalTask task;
    final Context taskContext;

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
      return taskContext;
    }

    @Override
    public ContextScope resumeForDispatch() {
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
