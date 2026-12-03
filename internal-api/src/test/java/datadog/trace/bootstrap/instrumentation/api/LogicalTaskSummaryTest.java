package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The summary task of the children a task forks past {@link LogicalTask#MAX_CHILDREN}. */
class LogicalTaskSummaryTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;
  private static final int SUMMARY_ID = LogicalTask.MAX_CHILDREN + 2;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();

  private LogicalTraceState trace(int budget) {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, budget, 10L);
  }

  /** Fills {@code parent}'s child cap, then forks {@code extra} more children past it. */
  private static List<LogicalTask> pastTheCap(LogicalTask parent, int extra) {
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(parent, 0L).resolve("child");
    }
    List<LogicalTask> members = new ArrayList<>();
    for (int i = 0; i < extra; i++) {
      LogicalTask member = LogicalTask.pendingChild(parent, 0L);
      member.resolve("child");
      members.add(member);
    }
    return members;
  }

  private static Object[] summaryEvent(List<Object[]> tasks, int index) {
    List<Object[]> summaries = new ArrayList<>();
    for (Object[] task : tasks) {
      if (((String) task[3]).startsWith(LogicalTasks.SUMMARY_PREFIX)) {
        summaries.add(task);
      }
    }
    return summaries.get(index);
  }

  @Test
  void overlappingRunsFlushAsOneSegmentFromFirstStartToLastEnd() {
    LogicalTraceState state = trace(10_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 3);
    members.get(0).emitSegment(5L, 1000L, 2000L);
    members.get(1).emitSegment(5L, 1500L, 3000L);
    assertTrue(sink.tasks.isEmpty(), "member runs are only summed while the request runs");

    assertTrue(state.emitRoot(7L, "root.op", 0, 5000L));

    assertEquals(2, sink.tasks.size(), "the summary segment, then the anchor");
    Object[] summary = sink.tasks.get(0);
    assertEquals(LRS, summary[0]);
    assertEquals(7L, summary[1]);
    assertEquals(SUMMARY_ID, summary[2]);
    assertEquals("summary:3:child", summary[3]);
    assertEquals(1000L, summary[6]);
    assertEquals(3000L, summary[7], "2500 ticks of runs cover the 2000 ticks they span");
    assertEquals(LogicalTaskSink.READY_KNOWN, summary[8]);
    assertTrue((long) summary[5] < 1000L, "ready when the first member was forked");
    assertEquals(
        (byte) (LogicalTaskSink.ANCHOR | LogicalTaskSink.READY_KNOWN), sink.tasks.get(1)[8]);
  }

  @Test
  void runsWithIdleGapsFlushTheirTotalTimeThenAnEmptySegmentAtTheLastEnd() {
    LogicalTraceState state = trace(10_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 2);
    members.get(0).emitSegment(5L, 1000L, 1010L);
    members.get(1).emitSegment(5L, 1900L, 2000L);

    state.emitRoot(7L, "root.op", 0, 5000L);

    assertEquals(3, sink.tasks.size(), "two summary segments, then the anchor");
    assertEquals(1000L, summaryEvent(sink.tasks, 0)[6]);
    assertEquals(1110L, summaryEvent(sink.tasks, 0)[7], "110 ticks of runs from the first start");
    assertEquals(2000L, summaryEvent(sink.tasks, 1)[6]);
    assertEquals(2000L, summaryEvent(sink.tasks, 1)[7], "empty: it only fixes the last end");
  }

  @Test
  void membersThatNeverRanFlushAnEmptySegmentAtTheirReadyTime() {
    LogicalTraceState state = trace(10_000);
    pastTheCap(state.rootTask(), 2);

    state.emitRoot(7L, "root.op", 0, 5000L);

    assertEquals(2, sink.tasks.size());
    Object[] summary = summaryEvent(sink.tasks, 0);
    assertEquals("summary:2:child", summary[3]);
    assertEquals(summary[5], summary[6], "a task with an event is known to the analyzer");
    assertEquals(summary[5], summary[7]);
  }

  @Test
  void memberRunsSpendNoBudget() {
    LogicalTraceState state = trace(10_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 1);
    int before = state.budget.get();

    for (int i = 0; i < 1000; i++) {
      members.get(0).emitSegment(5L, 1000L + i, 1001L + i);
    }

    assertEquals(before, state.budget.get());
    assertTrue(sink.tasks.isEmpty());
    assertFalse(state.budgetExhausted());
  }

  @Test
  void eachParentPastTheCapHasItsOwnSummaryTask() {
    LogicalTraceState state = trace(10_000);
    LogicalTask first = LogicalTask.pendingChild(state.rootTask(), 0L);
    first.resolve("first");
    LogicalTask second = LogicalTask.pendingChild(state.rootTask(), 0L);
    second.resolve("second");
    LogicalTask firstMember = pastTheCap(first, 1).get(0);
    LogicalTask secondMember = pastTheCap(second, 1).get(0);
    firstMember.emitSegment(5L, 1000L, 1010L);
    secondMember.emitSegment(5L, 1020L, 1030L);

    state.emitRoot(7L, "root.op", 0, 5000L);

    assertNotEquals(firstMember.id(), secondMember.id());
    assertEquals(3, sink.tasks.size());
    assertEquals(firstMember.id(), summaryEvent(sink.tasks, 0)[2]);
    assertEquals("summary:1:child", summaryEvent(sink.tasks, 0)[3]);
    assertEquals(secondMember.id(), summaryEvent(sink.tasks, 1)[2]);
  }

  @Test
  void childPastTheCapRunsInlineWhenNoBudgetIsLeftForTheSummary() {
    LogicalTraceState state = trace(LogicalTask.MAX_CHILDREN + 1);

    LogicalTask member = pastTheCap(state.rootTask(), 1).get(0);

    assertTrue(member.isInline());
    assertTrue(state.budgetExhausted());
    state.emitRoot(7L, "root.op", 0, 5000L);
    assertEquals(1, sink.tasks.size(), "no summary task, only the anchor");
  }
}
