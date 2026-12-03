package datadog.trace.core.scopemanager;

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
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskAdoptionScopeForkedTest extends DDCoreJavaSpecification {
  private LogicalTaskScopeForkedTest.RecordingSink sink;
  private CoreTracer tracer;
  private ContinuableScopeManager scopeManager;

  @BeforeEach
  void buildTracer() {
    assertTrue(LogicalTasks.CONFIGURED);
    sink = new LogicalTaskScopeForkedTest.RecordingSink();
    tracer =
        tracerBuilder()
            .writer(new ListWriter())
            .profilingContextIntegration(new LogicalTaskScopeForkedTest.SinkIntegration(sink))
            .build();
    scopeManager = ScopeManagerTestBridge.getScopeManager(tracer);
  }

  /**
   * A wrapper (an executor's runner, a virtual thread) that adopted the task it runs reports its
   * id, but the task's segment is its own activation only: the wrapper's prologue and epilogue are
   * not the task's active time.
   */
  @Test
  void adoptedTaskSegmentEndsWithItsOwnActivation() {
    AgentSpan root = tracer.buildSpan("test", "root.op").start();
    ContextScope scope = tracer.activateSpan(root);
    ContextContinuation task = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.describe(task, new LogicalTaskScopeForkedTest.Work());
    ContextContinuation wrapper = scopeManager.capture(scopeManager.currentContext());
    LogicalTasks.adoptOrDescribe(wrapper, LogicalTasks.logicalTaskOf(task), new Object());

    long afterTask;
    try (ContextScope ignored = wrapper.resume()) {
      assertEquals(2, LogicalTasks.taskOf(scopeManager.currentContext()).id());
      task.resume().close();
      afterTask = sink.currentTicks();
      assertEquals(2, LogicalTasks.taskOf(scopeManager.currentContext()).id(), "the epilogue");
    }
    scope.close();
    root.finish();

    List<LogicalTaskScopeForkedTest.TaskEvent> segments = sink.segmentsOf(2);
    assertEquals(1, segments.size(), "one segment: " + segments.size());
    assertTrue(segments.get(0).endTicks < afterTask, "the segment ends with the task's scope");
    assertEquals(1, sink.edgesOfKind(LogicalTaskSink.FORK), "the wrapper forks no task");
  }
}
