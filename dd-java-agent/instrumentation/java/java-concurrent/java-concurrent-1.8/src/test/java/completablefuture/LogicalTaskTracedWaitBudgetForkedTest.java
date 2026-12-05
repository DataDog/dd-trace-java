// Copyright 2026 Datadog, Inc.
package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_BUDGET_MAX;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.TaskBlockHelper;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The TaskBlocks of a sampled request spend its CPA budget like its other events, so their count
 * per request is bounded. The budget max equals the budget: no extra slots are drawn. Forked:
 * {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_BUDGET, value = "20")
@WithConfig(key = PROFILING_CPA_BUDGET_MAX, value = "20")
class LogicalTaskTracedWaitBudgetForkedTest extends AbstractInstrumentationTest {
  private static final int BUDGET = 20;
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

  @BeforeAll
  static void installCpaTracer() {
    tracer.close();
    writer = new ListWriter();
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .profilingContextIntegration(PROFILING)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void enableTracedWaits() {
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
    PROFILING.tracedWaitsEnabled(true);
  }

  @Test
  void tracedWaitsOfOneRequestStopAtItsBudget() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      for (int i = 0; i < 3 * BUDGET; i++) {
        TaskBlockHelper.sleep(2);
      }
    }
    root.finish();

    int waits = PROFILING.tracedWaits().size();
    assertTrue(waits > 0, "the first waits fit the budget: " + PROFILING);
    assertTrue(waits <= BUDGET, waits + " waits past a budget of " + BUDGET + ": " + PROFILING);
  }
}
