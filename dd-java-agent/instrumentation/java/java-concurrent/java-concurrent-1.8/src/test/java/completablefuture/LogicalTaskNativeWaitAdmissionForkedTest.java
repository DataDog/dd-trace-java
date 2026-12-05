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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import completablefuture.LogicalTaskWaitAndSinkForkedTest.RecordingIntegration;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The profiler times the monitor and {@code Object.wait} waits of a sampled task natively and asks
 * {@link LogicalTasks#admitNativeWait} before it records one: only for the task the thread runs,
 * and only while its trace budget has a slot. The budget max equals the budget: no extra slots.
 * Forked: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_ENABLED, value = "true")
@WithConfig(key = PROFILING_DATADOG_PROFILER_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = PROFILING_CPA_BUDGET, value = "20")
@WithConfig(key = PROFILING_CPA_BUDGET_MAX, value = "20")
class LogicalTaskNativeWaitAdmissionForkedTest extends AbstractInstrumentationTest {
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
  void reset() {
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
  }

  @Test
  void onlyTheRunningTaskIsAdmittedAndOnlyWithinItsBudget() {
    int[] admitted = new int[1];
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      int task = runningTaskId();
      assertFalse(LogicalTasks.admitNativeWait(task + 1), "another task's id");
      assertFalse(LogicalTasks.admitNativeWait(0), "no task");
      for (int i = 0; i < 3 * BUDGET; i++) {
        if (LogicalTasks.admitNativeWait(task)) {
          admitted[0]++;
        }
      }
    }
    root.finish();
    assertTrue(admitted[0] > 0, "the first waits fit the budget");
    assertTrue(admitted[0] <= BUDGET, admitted[0] + " waits past a budget of " + BUDGET);
  }

  @Test
  void aThreadOutsideTheTraceIsNotAdmitted() throws Exception {
    int[] task = new int[1];
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      task[0] = runningTaskId();
    }
    boolean[] outside = new boolean[1];
    Thread untraced = new Thread(() -> outside[0] = LogicalTasks.admitNativeWait(task[0]));
    untraced.start();
    untraced.join();
    root.finish();
    assertFalse(outside[0], "an untraced thread runs no task");
    assertFalse(LogicalTasks.admitNativeWait(task[0]), "the scope closed");
  }

  @Test
  void aVirtualThreadRunningAForkedTaskIsAdmittedForThatTask() throws Exception {
    ThreadFactory factory = virtualThreadFactory();
    ExecutorService executor = Executors.newSingleThreadExecutor(factory);
    int[] seen = new int[2];
    boolean[] admitted = new boolean[2];
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      seen[0] = runningTaskId();
      executor
          .submit(() -> {
            seen[1] = runningTaskId();
            admitted[0] = LogicalTasks.admitNativeWait(seen[1]);
            admitted[1] = LogicalTasks.admitNativeWait(seen[0]);
          })
          .get();
    } finally {
      executor.shutdownNow();
    }
    root.finish();
    assertTrue(seen[1] > 0 && seen[1] != seen[0], "the submit forked a task: " + seen[1]);
    assertTrue(admitted[0], "the virtual thread's own task");
    assertFalse(admitted[1], "the root does not run on the virtual thread");
  }

  private static int runningTaskId() {
    assertTrue(LogicalTasks.mayRunSampledTask(), "the thread runs a sampled task");
    LogicalTask task = LogicalTasks.currentTask();
    assertNotNull(task);
    assertTrue(task.id() > 0, "the task has an id: " + task.id());
    return task.id();
  }

  /** {@code Thread.ofVirtual().factory()}, by reflection: this module compiles for Java 8. */
  private static ThreadFactory virtualThreadFactory() {
    Object builder;
    try {
      builder = Thread.class.getMethod("ofVirtual").invoke(null);
    } catch (NoSuchMethodException e) {
      assumeTrue(false, "virtual threads need JDK 21+");
      return null;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
    try {
      return (ThreadFactory)
          Class.forName("java.lang.Thread$Builder").getMethod("factory").invoke(builder);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
