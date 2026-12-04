package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Bounded client calls issued by a virtual thread, as a blocking socket read parks it. Forked: the
 * CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadClientCallForkedTest extends AbstractInstrumentationTest {
  private static final String TYPE = LogicalTasks.boundedCallType("test-client", "db");
  private static final CpaRecorder PROFILING = new CpaRecorder();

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
    PROFILING.reset();
  }

  @Test
  void callThatParksTheVirtualThreadCompletesItsTaskWhenItRemounts() throws Exception {
    runClientCallOnVirtualThread(true);

    // tasks: 1 root, 2 the virtual thread, 3 the call
    assertEquals(
        List.of(new CpaRecorder.Edge(3, 2, LogicalTaskSink.COMPLETE)),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "the call completes the virtual thread's task once: at the wake");
    assertEquals(1, bounded(), "the call is recorded by one bounded marker segment");
  }

  @Test
  void callThatNeverParksTheVirtualThreadCompletesItsTaskAtTheFinish() throws Exception {
    runClientCallOnVirtualThread(false);

    assertEquals(
        List.of(new CpaRecorder.Edge(3, 2, LogicalTaskSink.COMPLETE)),
        PROFILING.edges(LogicalTaskSink.COMPLETE),
        "a thread that stayed mounted is split at the finish, like a platform thread");
    assertEquals(1, bounded());
  }

  @Test
  void callOfAVirtualThreadWithoutLiveTraceStateAddsNoEdge() throws Exception {
    Thread thread = Thread.ofVirtual().start(() -> LockSupport.parkNanos(1_000_000));
    assertTrue(thread.join(Duration.ofSeconds(10)));

    assertTrue(PROFILING.edges(LogicalTaskSink.COMPLETE).isEmpty());
  }

  private long bounded() {
    return PROFILING.segments().stream().filter(s -> TYPE.equals(s.taskType())).count();
  }

  private void runClientCallOnVirtualThread(boolean parks) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          Thread.ofVirtual()
              .start(() -> {
                AgentSpan client = startSpan("test", "client.op");
                LogicalTasks.forkClientCall(client, TYPE);
                if (parks) {
                  // a blocking socket read: the virtual thread unmounts until data arrives
                  LockSupport.parkNanos(Duration.ofMillis(30).toNanos());
                }
                client.finish();
              });
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();
  }
}
