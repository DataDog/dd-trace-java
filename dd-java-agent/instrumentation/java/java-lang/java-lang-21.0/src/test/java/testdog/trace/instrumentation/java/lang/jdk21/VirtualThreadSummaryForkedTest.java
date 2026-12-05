package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The remote calls a task forks past its child cap, whose callbacks run on virtual threads, share
 * one remote summary task: its segments are written by the virtual threads that ran the callbacks,
 * never by the thread that ends the request. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadSummaryForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();
  private static final String REMOTE = "remote:grpc:UNARY:pkg.Service/Method";
  // LogicalTaskSink.OUTSTANDING_WINDOW; a literal so that the test states the wire value
  private static final byte WINDOW = 16;
  private static final int CAP = 256;
  private static final int MEMBERS = 60;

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
  void remoteCallsPastTheCapRunOnVirtualThreadsAndTheSummaryIsNeverOnTheRootsThread()
      throws Exception {
    String rootThread = Thread.currentThread().getName();
    AgentSpan root = startSpan("test", "root.op");
    List<LogicalTask> calls = new ArrayList<>();
    try (ContextScope ignored = activateSpan(root)) {
      for (int i = 0; i < CAP + MEMBERS; i++) {
        calls.add(LogicalTasks.forkRemoteCall(root, REMOTE));
      }
      List<Thread> threads = new ArrayList<>();
      for (LogicalTask call : calls) {
        threads.add(Thread.ofVirtual().start(new CallCallback(root, call)));
      }
      for (Thread thread : threads) {
        assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
      }
      // the root keeps working after every call is done
      LockSupport.parkNanos(20_000_000L);
    }
    root.finish();

    int summaryId = calls.get(CAP).id();
    assertNotEquals(calls.get(0).id(), summaryId, "past the cap the calls share a summary task");
    int segments = 0;
    int windows = 0;
    for (CpaRecorder.Segment segment : PROFILING.segments()) {
      if (segment.taskId() != summaryId) {
        continue;
      }
      assertTrue(
          segment.taskType().startsWith("summary:") && segment.taskType().endsWith(":" + REMOTE),
          "typed as a summary of remote calls: " + segment.taskType());
      assertNotEquals(rootThread, segment.thread(), "a summary segment on the root's thread");
      if ((segment.flags() & WINDOW) != 0) {
        windows++;
        assertTrue(segment.end() > segment.start(), "a window has a length");
      } else {
        segments++;
      }
    }
    assertTrue(segments >= MEMBERS, "a busy segment per call run, split where it parked");
    assertTrue(windows > 0, "the calls' outstanding windows were written");
    assertFalse(PROFILING.segments().isEmpty());
    assertEquals(1, PROFILING.anchors(), "one root anchor");
  }

  /** A callback of a remote call, on its own virtual thread; fields avoid bootstrap types. */
  static final class CallCallback implements Runnable {
    private final Object span;
    private final Object call;

    CallCallback(Object span, Object call) {
      this.span = span;
      this.call = call;
    }

    @Override
    public void run() {
      try (ContextScope scope =
          LogicalTasks.attachRemoteCall((AgentSpan) span, (LogicalTask) call)) {
        LockSupport.parkNanos(1_000_000L); // the callback yields its carrier
      }
    }
  }
}
