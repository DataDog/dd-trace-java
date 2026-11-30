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
  void waitsForEveryKnownDescendantAndAFullIdleInterval() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(2, IDLE_NANOS);
    AgentSpan root = root(1);
    AgentSpan sql = traces.startEntry(task("3"), 100, entryBuilder(), () -> root);
    AgentSpan job = mock(AgentSpan.class);
    AgentSpan stage = mock(AgentSpan.class);
    traces.trackChild(job, sql, 110);
    traces.trackChild(stage, job, 120);
    assertFalse(traces.finishChild(sql, 140, 5));
    assertFalse(traces.finishChild(job, 130, 6));
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(200));
    verify(root, never()).finish(anyLong());

    // A task completion timestamp can be newer than the stage completion timestamp.
    traces.recordWork(stage, 185);
    assertTrue(traces.finishChild(stage, 145, 201));
    assertEquals(1, traces.finishIdle(200 + IDLE_NANOS));
    verify(root, never()).finish(anyLong());

    AgentSpan resumed =
        traces.startEntry(
            task("3"),
            160,
            entryBuilder(),
            () -> {
              throw new AssertionError("an idle root should be reused");
            });
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(300));
    assertTrue(traces.finishChild(resumed, 180, 301));
    assertEquals(1, traces.finishIdle(300 + IDLE_NANOS));
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(301 + IDLE_NANOS));
    verify(root).finish(185_000);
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
    AgentSpan first = traces.startEntry(task("3"), 100, entryBuilder(), () -> firstRoot);
    AgentSpan second = traces.startEntry(task("4"), 200, entryBuilder(), () -> secondRoot);
    assertTrue(traces.finishChild(first, 110, 1));
    assertTrue(traces.finishChild(second, 220, 11));

    assertEquals(10, traces.finishIdle(1 + IDLE_NANOS));
    verify(firstRoot).finish(110_000);
    verify(secondRoot, never()).finish(anyLong());
    assertEquals(NO_IDLE_ROOTS, traces.finishIdle(11 + IDLE_NANOS));
    verify(secondRoot).finish(220_000);
  }

  @Test
  void boundsBothLiveRootsAndRetainedFinishedContexts() {
    DatabricksTaskTraces traces = new DatabricksTaskTraces(1, IDLE_NANOS);
    AgentSpan firstRoot = root(1);
    TaskRun firstTask = task("3");
    TaskRun secondTask = task("4");
    AgentSpan first = traces.startEntry(firstTask, 100, entryBuilder(), () -> firstRoot);
    assertNull(
        traces.startEntry(
            firstTask,
            104,
            entryBuilder(),
            () -> {
              throw new AssertionError("entry limit should prevent unbounded SQL tracking");
            }));
    assertTrue(traces.finishChild(first, 110, 0));
    assertNull(
        traces.startEntry(
            secondTask,
            115,
            entryBuilder(),
            () -> {
              throw new AssertionError("root limit should prevent creation");
            }));
    traces.finishIdle(IDLE_NANOS);

    SpanBuilder lateBuilder = entryBuilder();
    AgentSpan late =
        traces.startEntry(
            task("3"),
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
    assertFalse(traces.finishChild(late, 130, 1 + IDLE_NANOS));

    AgentSpan secondRoot = root(2);
    AgentSpan second = traces.startEntry(secondTask, 140, entryBuilder(), () -> secondRoot);
    assertTrue(traces.finishChild(second, 150, 2 + IDLE_NANOS));
    traces.finishIdle(2 + 2 * IDLE_NANOS);

    AgentSpan replacement = root(3);
    SpanBuilder afterEviction = entryBuilder();
    traces.startEntry(firstTask, 160, afterEviction, () -> replacement);
    verify(afterEviction).asChildOf(replacement.spanContext());
    traces.close();
    verify(replacement).finish(160_000);
    assertNull(traces.startEntry(secondTask, 170, entryBuilder(), () -> replacement));
  }

  private static SpanBuilder entryBuilder() {
    SpanBuilder builder = mock(SpanBuilder.class, RETURNS_SELF);
    AgentSpan child = mock(AgentSpan.class);
    when(builder.start()).thenReturn(child);
    return builder;
  }

  private static AgentSpan root(long id) {
    AgentSpan span = mock(AgentSpan.class);
    AgentSpanContext context = mock(AgentSpanContext.class);
    when(span.getTraceId()).thenReturn(DDTraceId.from(id));
    when(span.getSpanId()).thenReturn(id);
    when(span.spanContext()).thenReturn(context);
    return span;
  }

  private static TaskRun task(String taskRunId) {
    return new TaskRun("1", "2", taskRunId, 0);
  }
}
