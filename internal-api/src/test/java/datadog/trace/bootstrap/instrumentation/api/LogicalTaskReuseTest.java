package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import org.junit.jupiter.api.Test;

class LogicalTaskReuseTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTraceState state =
      new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, 2000, 10L);

  private LogicalTask recordedChild(LogicalTask parent) {
    LogicalTask child = LogicalTask.pendingChild(parent, 20L);
    child.describe(LogicalTaskReuseTest.class);
    child.claimPool("grpc-default-executor-");
    return child;
  }

  @Test
  void resubmittedRunTakesThePreviousIdWithoutAFork() {
    LogicalTask previous = recordedChild(state.rootTask());
    assertEquals(1, sink.edges.size());

    LogicalTask next = LogicalTask.pendingChild(state.rootTask(), 50L);
    next.reuse(previous);
    next.describe(Runnable.class);
    next.emitSegment(5L, 60L, 70L);

    assertEquals(previous.id(), next.id());
    assertTrue(next.ownsSegments());
    assertEquals(1, sink.edges.size(), "no FORK for the second run");
    assertArrayEquals(
        new Object[] {
          LRS,
          5L,
          previous.id(),
          LogicalTaskReuseTest.class.getName(),
          "grpc-default-executor-",
          50L,
          60L,
          70L,
          LogicalTaskSink.READY_KNOWN
        },
        sink.tasks.get(0),
        "the run keeps its own ready time under the previous task's id, type and pool");
  }

  @Test
  void runnableThatResubmitsItselfContinuesItsTask() {
    LogicalTask previous = recordedChild(state.rootTask());
    LogicalTask next = LogicalTask.pendingChild(previous, 50L);

    next.reuse(previous);
    next.resolve("fallback");

    assertEquals(previous.id(), next.id());
    assertEquals(1, sink.edges.size());
  }

  @Test
  void previousForkedByAnotherParentIsNotReused() {
    LogicalTask otherParent = recordedChild(state.rootTask());
    LogicalTask previous = recordedChild(otherParent);
    LogicalTask next = LogicalTask.pendingChild(state.rootTask(), 50L);

    next.reuse(previous);
    next.resolve("fallback");

    assertNotEquals(previous.id(), next.id());
    assertEquals(3, sink.edges.size(), "a FORK each");
  }

  @Test
  void previousOfAnotherTraceIsNotReused() {
    LogicalTraceState other = new LogicalTraceState(sink, 43L, System.nanoTime() + TTL, 2000, 10L);
    LogicalTask previous = recordedChild(other.rootTask());
    LogicalTask next = LogicalTask.pendingChild(state.rootTask(), 50L);

    next.reuse(previous);
    next.resolve("fallback");

    assertEquals(2, next.id(), "a new task of this trace");
    assertEquals(2, sink.edges.size());
  }

  @Test
  void inlinePreviousIsNotReused() {
    LogicalTask previous = LogicalTask.pendingChild(state.rootTask(), 20L);
    previous.inline();
    LogicalTask next = LogicalTask.pendingChild(state.rootTask(), 50L);

    next.reuse(previous);
    next.resolve("fallback");

    assertFalse(next.isInline());
    assertEquals(2, next.id());
  }

  @Test
  void rootIsNeverReused() {
    LogicalTask next = LogicalTask.pendingChild(state.rootTask(), 50L);

    next.reuse(state.rootTask());
    next.resolve("fallback");

    assertEquals(2, next.id());
  }

  @Test
  void recordedTaskIsNotRenumbered() {
    LogicalTask previous = recordedChild(state.rootTask());
    LogicalTask next = recordedChild(state.rootTask());

    next.reuse(previous);

    assertEquals(3, next.id());
  }

  @Test
  void staticReuseIsInertWhenCpaIsNotConfigured() {
    assertFalse(LogicalTasks.REUSE_RESUBMITTED);
    LogicalTask previous = recordedChild(state.rootTask());
    LogicalTask next = LogicalTask.pendingChild(state.rootTask(), 50L);

    LogicalTasks.reuse(new Carrier(next), previous);
    next.resolve("fallback");

    assertNotEquals(previous.id(), next.id());
  }

  private static final class Carrier implements ContextContinuation, LogicalTask.Holder {
    private final LogicalTask task;

    Carrier(LogicalTask task) {
      this.task = task;
    }

    @Override
    public LogicalTask logicalTask() {
      return task;
    }

    @Override
    public Context taskContext() {
      return Context.root();
    }

    @Override
    public ContextScope resumeForDispatch() {
      return null;
    }

    @Override
    public ContextContinuation hold() {
      return this;
    }

    @Override
    public ContextScope resume() {
      return null;
    }

    @Override
    public void release() {}

    @Override
    public Context context() {
      return Context.root();
    }
  }
}
