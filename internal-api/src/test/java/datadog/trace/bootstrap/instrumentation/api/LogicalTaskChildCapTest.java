package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The engine's child cap decides how many children of a task are recorded one by one. */
class LogicalTaskChildCapTest {
  private static final long TTL = SECONDS.toNanos(60);

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private LogicalTraceState state;

  private LogicalTask rootOfEngineWithCap(int cap) {
    LogicalTasks engine = new LogicalTasks(sink, 1.0, 10_000, TTL, 10_000, 0, 0, cap);
    state = engine.sampleRoot(42L, 0.0, System.nanoTime());
    assertNotNull(state);
    return state.rootTask();
  }

  @AfterEach
  void endTrace() {
    state.emitRoot(7L, "root.op", 0, 5_000L); // takes the trace off the live registry
  }

  @Test
  void childrenPastTheConfiguredCapShareOneSummaryTask() {
    LogicalTask root = rootOfEngineWithCap(3);
    for (int i = 0; i < 3; i++) {
      LogicalTask child = LogicalTask.pendingChild(root, 0L);
      child.resolve("child");
      assertEquals(2 + i, child.id(), "the first 3 children get an id each");
    }
    assertEquals(3, sink.edges.size(), "one FORK per recorded child");

    LogicalTask first = LogicalTask.pendingChild(root, 0L);
    first.resolve("child");
    LogicalTask second = LogicalTask.pendingChild(root, 0L);
    second.resolve("child");

    assertEquals(5, first.id(), "the 4th child reports the summary task, whose id follows the 3");
    assertEquals(5, second.id(), "later children join the same summary task");
    assertEquals(4, sink.edges.size(), "one FORK for the summary, none for its members");
  }

  @Test
  void aCapBelowOneCountsAsOne() {
    LogicalTask root = rootOfEngineWithCap(0);

    LogicalTask recorded = LogicalTask.pendingChild(root, 0L);
    recorded.resolve("child");
    LogicalTask summarized = LogicalTask.pendingChild(root, 0L);
    summarized.resolve("child");
    LogicalTask member = LogicalTask.pendingChild(root, 0L);
    member.resolve("child");

    assertEquals(2, recorded.id());
    assertEquals(3, summarized.id(), "the 2nd child is already the summary task");
    assertEquals(3, member.id(), "and the 3rd joins it");
  }
}
