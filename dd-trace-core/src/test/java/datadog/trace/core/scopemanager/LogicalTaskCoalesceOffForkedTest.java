package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_COALESCE_SEGMENTS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_REUSE_RESUBMITTED_TASKS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.Work;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;

/** Forked: {@link LogicalTasks#COALESCE_SEGMENTS} is read once per JVM. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_REUSE_RESUBMITTED_TASKS, value = "true")
@WithConfig(key = PROFILING_CPA_COALESCE_SEGMENTS, value = "false")
class LogicalTaskCoalesceOffForkedTest extends DDCoreJavaSpecification {
  @Test
  void withCoalescingOffEachRunOfTheTaskIsItsOwnSegment() {
    assertFalse(LogicalTasks.COALESCE_SEGMENTS);
    RecordingSink sink = new RecordingSink();
    CoreTracer tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new SinkIntegration(sink))
            .build();
    ContinuableScopeManager scopeManager = ScopeManagerTestBridge.getScopeManager(tracer);
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope rootScope = tracer.activateSpan(root);
    ContextContinuation first = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(first, new Work());
    LogicalTask task = LogicalTasks.logicalTaskOf(first);

    try (ContextScope outer = first.resume()) {
      ContextContinuation again = scopeManager.capture(scopeManager.currentContext());
      LogicalTasks.reuse(again, task);
      try (ContextScope inner = again.resume()) {
        assertEquals(task.id(), LogicalTasks.taskOf(scopeManager.currentContext()).id());
      }
    }
    rootScope.close();
    root.finish();

    assertEquals(3, sink.segmentsOf(task.id()).size(), "outer, inner and outer again");
  }
}
