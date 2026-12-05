package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_CHILD_CAP;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;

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

/** Forked: the child cap reaches {@link LogicalTasks} through the tracer's config. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_CHILD_CAP, value = "3")
class LogicalTaskChildCapForkedTest extends DDCoreJavaSpecification {
  @Test
  void childrenPastTheConfiguredCapShareOneSummaryTask() {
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
    for (int i = 0; i < 8; i++) {
      tasks.add(scopeManager.capture(scopeManager.currentContext()));
      LogicalTasks.describe(tasks.get(i), new Work());
    }
    tasks.forEach(ContextContinuation::release);
    scope.close();
    root.finish();

    assertEquals(
        4, sink.edgesOfKind(LogicalTaskSink.FORK), "3 children of the cap, 1 summary for the 5");
  }
}
