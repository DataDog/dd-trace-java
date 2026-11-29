package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.await;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.join;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.referenceLinesOfEachWorker;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.run;
import static datadog.trace.civisibility.coverage.probe.TestWindow.sharedLines;
import static datadog.trace.civisibility.coverage.probe.TestWindow.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextHandle;
import datadog.context.ContextScope;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.ProbeScopeListener;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * With the stats directory set, threads count the methods they start with no window open under an
 * owner that a lookup from their context would change. The tracer does not tell scope listeners
 * about a swap to no scope, so after one the thread keeps its owner until the next change: its
 * methods are counted. Forked, since the recorder reads the stats directory once.
 */
class ProbeStaleOwnerForkedTest {

  /** The methods a worker starts: run, common, and the worker's own. */
  private static final int METHODS_PER_WORKER = 3;

  private static final File STATS_DIRECTORY;

  static {
    try {
      STATS_DIRECTORY = Files.createTempDirectory("probe-stats").toFile();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    // before the recorder's class initializes
    System.setProperty(ProbeRecorder.STATS_DIRECTORY_PROPERTY, STATS_DIRECTORY.getPath());
  }

  /** Reference lines of each worker run alone. */
  private static final List<Map<String, BitSet>> WORKER_LINES = new ArrayList<>();

  private static AgentTracer.TracerAPI original;
  private static CoreTracer tracer;

  @BeforeAll
  static void setUp() {
    WORKER_LINES.addAll(referenceLinesOfEachWorker());
    original = AgentTracer.get();
    tracer = CoreTracer.builder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    new ProbeScopeListener().withTracer(tracer);
  }

  @AfterAll
  static void tearDown() {
    AgentTracer.forceRegister(original);
    tracer.close();
    // the counts written at exit have nowhere to go
    assertTrue(STATS_DIRECTORY.delete());
  }

  @Test
  void scopesThatBecomeActiveAndCloseLeaveNoStaleOwner() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    long noWindowEntries = ProbeRecorder.getNoWindowEntryCount();
    long staleOwnerEntries = ProbeRecorder.getStaleOwnerEntryCount();
    CountDownLatch opened = new CountDownLatch(1);
    AtomicReference<AgentSpan> span = new AtomicReference<>();
    // created before the window opens, so it is handed none
    Thread thread =
        new Thread(() -> {
          await(opened);
          try (ContextScope scope = tracer.activateSpan(span.get())) {
            run(loader, 0);
          }
          run(loader, 1);
        });
    thread.start();
    TestWindow window = new TestWindow();
    span.set(window.startTestSpan(tracer));
    Map<String, BitSet> lines;
    try {
      opened.countDown();
      join(thread);
    } finally {
      span.get().finish();
      lines = window.closeAndCollect();
    }

    assertEquals(WORKER_LINES.get(0), lines);
    assertEquals(WORKER_LINES.get(1), sharedLines(loader));
    assertEquals(2 * METHODS_PER_WORKER, ProbeRecorder.getNoWindowEntryCount() - noWindowEntries);
    assertEquals(0, ProbeRecorder.getStaleOwnerEntryCount() - staleOwnerEntries);
  }

  @Test
  void methodsAfterASwapToNoScopeKeepTheOwnerAndAreCounted() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    long staleOwnerEntries = ProbeRecorder.getStaleOwnerEntryCount();
    CountDownLatch opened = new CountDownLatch(1);
    AtomicReference<AgentSpan> span = new AtomicReference<>();
    // created before the window opens, so it is handed none
    Thread thread =
        new Thread(() -> {
          await(opened);
          try (ContextScope scope = tracer.activateSpan(span.get())) {
            run(loader, 0);
            ContextHandle swappedOut = tracer.swap(Context.root());
            try {
              run(loader, 1);
            } finally {
              tracer.swap(swappedOut);
            }
            run(loader, 2);
          }
        });
    thread.start();
    TestWindow window = new TestWindow();
    span.set(window.startTestSpan(tracer));
    Map<String, BitSet> lines;
    try {
      opened.countDown();
      join(thread);
    } finally {
      span.get().finish();
      lines = window.closeAndCollect();
    }

    // a lookup at each method would have given the second worker's lines to Shared
    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(1), WORKER_LINES.get(2)), lines);
    assertTrue(sharedLines(loader).isEmpty());
    assertEquals(METHODS_PER_WORKER, ProbeRecorder.getStaleOwnerEntryCount() - staleOwnerEntries);
  }
}
