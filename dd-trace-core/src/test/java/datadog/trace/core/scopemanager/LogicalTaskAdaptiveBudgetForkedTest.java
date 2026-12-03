package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET_EXTRA_CHUNK;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET_EXTRA_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET_MAX;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.ScopeManagerTestBridge;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.RecordingSink;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.SinkIntegration;
import datadog.trace.core.scopemanager.LogicalTaskScopeForkedTest.Work;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Forked: the budget settings reach {@link LogicalTasks} through the tracer's config. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_BUDGET, value = "4")
@WithConfig(key = PROFILING_CPA_BUDGET_MAX, value = "50")
@WithConfig(key = PROFILING_CPA_BUDGET_EXTRA_RATE, value = "100000")
@WithConfig(key = PROFILING_CPA_BUDGET_EXTRA_CHUNK, value = "10")
class LogicalTaskAdaptiveBudgetForkedTest extends DDCoreJavaSpecification {
  @Test
  void requestPastItsStartingBudgetKeepsRecordingUpToTheHardMaximum() {
    RecordingSink sink = new RecordingSink();
    CoreTracer tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new SinkIntegration(sink))
            .build();
    ContinuableScopeManager scopeManager = ScopeManagerTestBridge.getScopeManager(tracer);
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    List<ContextContinuation> tasks = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      tasks.add(scopeManager.capture(scopeManager.currentContext()));
      LogicalTasks.describe(tasks.get(i), new Work());
    }
    assertEquals(20, sink.edgesOfKind(LogicalTaskSink.FORK), "4 slots alone would record 3");
    assertTrue(sink.anchors().isEmpty());

    for (int i = 20; i < 60; i++) {
      tasks.add(scopeManager.capture(scopeManager.currentContext()));
      LogicalTasks.describe(tasks.get(i), new Work());
    }
    tasks.forEach(ContextContinuation::release);
    scope.close();
    root.finish();

    assertEquals(
        49,
        sink.edgesOfKind(LogicalTaskSink.FORK),
        "the hard maximum of 50 slots leaves 49 usable ones, 1 is reserved for the anchor");
    assertTrue(sink.segmentsOf(1).isEmpty(), "the root segment found the budget spent");
    assertEquals(1, sink.anchors().size());
  }
}
