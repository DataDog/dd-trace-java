package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_REUSE_RESUBMITTED_TASKS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.ScopeManagerTestBridge;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.RecordingSink;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.SinkIntegration;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.TaskEvent;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.Work;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Forked: {@link LogicalTasks#CONFIGURED} and {@link LogicalTasks#COALESCE_SEGMENTS} are per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_REUSE_RESUBMITTED_TASKS, value = "true")
class LogicalTaskCoalesceForkedTest extends DDCoreJavaSpecification {
  private RecordingSink sink;
  private CoreTracer tracer;
  private ContinuableScopeManager scopeManager;

  @BeforeEach
  void buildTracer() {
    assertTrue(LogicalTasks.COALESCE_SEGMENTS);
    sink = new RecordingSink();
    tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new SinkIntegration(sink))
            .build();
    scopeManager = ScopeManagerTestBridge.getScopeManager(tracer);
  }

  @Test
  void anotherRunOfTheOpenTaskKeepsOneSegmentWithNoGap() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope rootScope = tracer.activateSpan(root);
    ContextContinuation first = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(first, new Work());
    LogicalTask task = LogicalTasks.logicalTaskOf(first);

    try (ContextScope outer = first.resume()) {
      // a runnable resubmitted from its own run and run inline by a direct executor
      ContextContinuation again = scopeManager.capture(scopeManager.currentContext());
      LogicalTasks.reuse(again, task);
      try (ContextScope inner = again.resume()) {
        assertEquals(task.id(), LogicalTasks.taskOf(scopeManager.currentContext()).id());
      }
    }
    rootScope.close();
    root.finish();

    List<TaskEvent> segments = sink.segmentsOf(task.id());
    assertEquals(1, segments.size(), "outer, inner and outer again are one run of the task");
    assertTrue(segments.get(0).startTicks < segments.get(0).endTicks);
  }

  @Test
  void aTaskOfAnotherTraceWithTheSameIdDoesNotJoinTheOpenSegment() {
    AgentSpan rootA = tracer.buildSpan("test", "a.op").start();
    AgentSpan rootB = tracer.buildSpan("test", "b.op").start();
    ContextScope scopeA = tracer.activateSpan(rootA);
    ContextContinuation inB = scopeManager.capture(Context.root().with(rootB));
    ContextContinuation inA = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(inA, new Work());
    LogicalTasks.describe(inB, new Work());
    LogicalTask taskA = LogicalTasks.logicalTaskOf(inA);
    LogicalTask taskB = LogicalTasks.logicalTaskOf(inB);
    assertEquals(taskA.id(), taskB.id(), "both are the first task forked from their root");

    try (ContextScope a = inA.resume()) {
      try (ContextScope b = inB.resume()) {
        assertEquals(taskB.id(), LogicalTasks.taskOf(scopeManager.currentContext()).id());
      }
    }
    scopeA.close();
    rootB.finish();
    rootA.finish();

    assertEquals(
        2, segmentsOfTrace(rootA.getSpanId(), taskA.id()), "A runs, B runs inside, A resumes");
    assertEquals(1, segmentsOfTrace(rootB.getSpanId(), taskB.id()));
  }

  private long segmentsOfTrace(long localRootSpanId, int taskId) {
    return sink.segmentsOf(taskId).stream()
        .filter(event -> event.localRootSpanId == localRootSpanId)
        .count();
  }
}
