package datadog.trace.instrumentation.spark;

import static datadog.trace.instrumentation.spark.DatabricksTaskTraces.NO_IDLE_ROOTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.api.DDTraceId;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.NoopAgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.SpanBuilder;
import datadog.trace.instrumentation.spark.DatabricksTaskTraces.TaskRun;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DatabricksTaskTracesTest {
  private static final long IDLE_NANOS = 30;

  @Test
  void nestedWorkUpdatesRootDurationWithoutExtendingIdleDeadline() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(2, IDLE_NANOS);
    AgentSpan root = root(1);
    AgentSpan sql = traces.startEntry(task("3"), 100, entryBuilder(root, 2), () -> root);
    AgentSpan job =
        traces.startEntry(
            task("3"),
            110,
            entryBuilder(root, 3),
            () -> {
              throw new AssertionError("direct jobs should reuse the task root");
            });
    AgentSpan nestedJob = span(root.getTraceId(), 4);
    AgentSpan nestedStage = span(root.getTraceId(), 5);

    assertFalse(traces.isTracking(nestedJob));
    assertFalse(traces.finishEntry(sql, 140, 5));
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(100));
    assertTrue(traces.finishEntry(job, 150, 6));
    assertFalse(traces.finishEntry(nestedJob, 180, 35));
    traces.recordWork(nestedStage, 185);
    traces.recordWork(null, 250);

    assertEquals(1, traces.finishIdle(35));
    verify(root, never()).finish(anyLong());
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(36));
    traces.recordWork(nestedStage, 300);
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(400));
    verify(root).finish(185_000);
    verify(nestedJob, never()).finish(anyLong());
    verify(nestedStage, never()).finish(anyLong());
  }

  @Test
  void resumingEntryStartsANewFullIdleInterval() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(1, IDLE_NANOS);
    AgentSpan root = root(1);
    AgentSpan first = traces.startEntry(task("3"), 100, entryBuilder(root, 2), () -> root);
    assertTrue(traces.finishEntry(first, 110, 0));
    assertEquals(5, traces.finishIdle(25));

    AgentSpan resumed =
        traces.startEntry(
            task("3"),
            120,
            entryBuilder(root, 3),
            () -> {
              throw new AssertionError("an idle root should be reused");
            });
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(30));
    assertTrue(traces.finishEntry(resumed, 180, 100));

    assertEquals(1, traces.finishIdle(129));
    verify(root, never()).finish(anyLong());
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(130));
    verify(root).finish(180_000);
  }

  @Test
  void duplicateCompletionDoesNotDecrementActiveEntriesTwice() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(2, IDLE_NANOS);
    AgentSpan root = root(1);
    AgentSpan first = traces.startEntry(task("3"), 100, entryBuilder(root, 2), () -> root);
    AgentSpan second =
        traces.startEntry(
            task("3"),
            110,
            entryBuilder(root, 3),
            () -> {
              throw new AssertionError("entries should share the task root");
            });

    assertFalse(traces.finishEntry(first, 120, 0));
    assertFalse(traces.finishEntry(first, 130, 5));
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(20));
    assertTrue(traces.finishEntry(second, 140, 20));
    assertEquals(1, traces.finishIdle(49));
    verify(root, never()).finish(anyLong());
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(50));
    verify(root).finish(140_000);
  }

  @Test
  void keepsOtherIdleDeadlinesWhenSeveralRootsShareOneSweep() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(2, IDLE_NANOS);
    AgentSpan firstRoot = root(1);
    AgentSpan secondRoot = root(2);
    doAnswer(
            ignored -> {
              assertFalse(Thread.holdsLock(traces), "trace publication must not hold the lock");
              return null;
            })
        .when(firstRoot)
        .finish(110_000);
    AgentSpan first =
        traces.startEntry(task("3"), 100, entryBuilder(firstRoot, 3), () -> firstRoot);
    AgentSpan second =
        traces.startEntry(task("4"), 200, entryBuilder(secondRoot, 4), () -> secondRoot);
    assertTrue(traces.finishEntry(first, 110, 1));
    assertTrue(traces.finishEntry(second, 220, 11));

    assertEquals(10, traces.finishIdle(1 + IDLE_NANOS));
    verify(firstRoot).finish(110_000);
    verify(secondRoot, never()).finish(anyLong());
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(11 + IDLE_NANOS));
    verify(secondRoot).finish(220_000);
  }

  @Test
  void boundsLiveRootsAndFinishedContextsAndClosesRoots() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(1, IDLE_NANOS);
    AgentSpan firstRoot = root(1);
    TaskRun firstTask = task("3");
    TaskRun secondTask = task("4");
    AgentSpan first =
        traces.startEntry(firstTask, 100, entryBuilder(firstRoot, 2), () -> firstRoot);
    assertNull(
        traces.startEntry(
            firstTask,
            104,
            entryBuilder(firstRoot, 3),
            () -> {
              throw new AssertionError("entry limit should prevent unbounded SQL tracking");
            }));
    assertTrue(traces.finishEntry(first, 110, 0));
    assertNull(
        traces.startEntry(
            secondTask,
            115,
            entryBuilder(DDTraceId.from(2), 4),
            () -> {
              throw new AssertionError("root limit should prevent creation");
            }));
    traces.finishIdle(IDLE_NANOS);

    SpanBuilder lateBuilder = entryBuilder(firstRoot, 5);
    AgentSpan late =
        traces.startEntry(
            firstTask,
            120,
            lateBuilder,
            () -> {
              throw new AssertionError("late work should reuse the finished root");
            });
    ArgumentCaptor<AgentSpanContext> parent = ArgumentCaptor.forClass(AgentSpanContext.class);
    verify(lateBuilder).asChildOf(parent.capture());
    assertEquals(firstRoot.getTraceId(), parent.getValue().getTraceId());
    assertEquals(firstRoot.getSpanId(), parent.getValue().getSpanId());
    assertSame(NoopAgentTraceCollector.INSTANCE, parent.getValue().getTraceCollector());
    assertFalse(traces.isTracking(late));
    assertFalse(traces.finishEntry(late, 130, 1 + IDLE_NANOS));

    AgentSpan secondRoot = root(2);
    AgentSpan second =
        traces.startEntry(secondTask, 140, entryBuilder(secondRoot, 6), () -> secondRoot);
    assertTrue(traces.finishEntry(second, 150, 2 + IDLE_NANOS));
    traces.finishIdle(2 + 2 * IDLE_NANOS);

    AgentSpan replacement = root(3);
    SpanBuilder afterEviction = entryBuilder(replacement, 7);
    AgentSpan replacementEntry =
        traces.startEntry(firstTask, 160, afterEviction, () -> replacement);
    verify(afterEviction).asChildOf(replacement.spanContext());
    traces.close();
    traces.recordWork(replacementEntry, 170);
    verify(replacement).finish(160_000);
    assertNull(traces.startEntry(secondTask, 180, entryBuilder(replacement, 8), () -> replacement));
  }

  private static SpanBuilder entryBuilder(AgentSpan root, long spanId) {
    return entryBuilder(root.getTraceId(), spanId);
  }

  private static SpanBuilder entryBuilder(DDTraceId traceId, long spanId) {
    AgentSpan entry = span(traceId, spanId);
    SpanBuilder builder = mock(SpanBuilder.class, RETURNS_SELF);
    when(builder.start()).thenReturn(entry);
    return builder;
  }

  private static AgentSpan root(long id) {
    AgentSpan span = span(DDTraceId.from(id), id);
    AgentSpanContext context = mock(AgentSpanContext.class);
    when(span.spanContext()).thenReturn(context);
    return span;
  }

  private static AgentSpan span(DDTraceId traceId, long id) {
    AgentSpan span = mock(AgentSpan.class);
    when(span.getTraceId()).thenReturn(traceId);
    when(span.getSpanId()).thenReturn(id);
    return span;
  }

  private static TaskRun task(String taskRunId) {
    return new TaskRun("1", "2", taskRunId, 0);
  }
}
