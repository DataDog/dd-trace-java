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

import datadog.context.ContextScope;
import datadog.trace.api.civisibility.coverage.ProbeScopeListener;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * On a thread with no window open, the owner of the code is looked up from the context again only
 * after a change: a scope becomes active or closes on the thread, the owner's window closes, or a
 * window that was open on the thread closes. Between changes, the thread keeps the owner it found.
 * A scope whose span is not valid is not a change.
 */
@ExtendWith(NoDroppedEntries.class)
class ProbeOwnerCacheTest {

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
  }

  @Test
  void eachScopeThatBecomesActiveOrClosesChangesTheOwner() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    CountDownLatch opened = new CountDownLatch(1);
    AtomicReference<AgentSpan> outerSpan = new AtomicReference<>();
    AtomicReference<AgentSpan> innerSpan = new AtomicReference<>();
    // created before the windows open, so it is handed none
    Thread thread =
        new Thread(() -> {
          await(opened);
          try (ContextScope outer = tracer.activateSpan(outerSpan.get())) {
            run(loader, 0);
            try (ContextScope inner = tracer.activateSpan(innerSpan.get())) {
              run(loader, 1);
            }
            run(loader, 2);
          }
          run(loader, 1);
        });
    thread.start();
    TestWindow outer = new TestWindow();
    TestWindow inner = new TestWindow();
    outerSpan.set(outer.startTestSpan(tracer));
    innerSpan.set(inner.startTestSpan(tracer));
    Map<String, BitSet> outerLines;
    Map<String, BitSet> innerLines;
    try {
      opened.countDown();
      join(thread);
    } finally {
      innerSpan.get().finish();
      outerSpan.get().finish();
      innerLines = inner.closeAndCollect();
      outerLines = outer.closeAndCollect();
    }

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(2)), outerLines);
    assertEquals(WORKER_LINES.get(1), innerLines);
    assertEquals(WORKER_LINES.get(1), sharedLines(loader));
  }

  @Test
  void aScopeWhoseSpanIsNotValidLeavesTheOwnerAsItIs() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    CountDownLatch opened = new CountDownLatch(1);
    AtomicReference<AgentSpan> span = new AtomicReference<>();
    // created before the window opens, so it is handed none
    Thread thread =
        new Thread(() -> {
          await(opened);
          try (ContextScope scope = tracer.activateSpan(span.get())) {
            run(loader, 0);
            // the no-op span stops the context from propagating, as around caffeine's maintenance
            try (ContextScope noop = tracer.activateSpan(AgentTracer.noopSpan())) {
              run(loader, 1);
            }
            run(loader, 2);
          }
        });
    thread.start();
    TestWindow test = new TestWindow();
    span.set(test.startTestSpan(tracer));
    Map<String, BitSet> testLines;
    try {
      opened.countDown();
      join(thread);
    } finally {
      span.get().finish();
      testLines = test.closeAndCollect();
    }

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(1), WORKER_LINES.get(2)), testLines);
    assertTrue(sharedLines(loader).isEmpty());
  }

  @Test
  void aThreadWhoseOwnerClosesUnderTheSameScopeFollowsTheWindowItWasHanded() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    CountDownLatch opened = new CountDownLatch(1);
    CountDownLatch ranForTest = new CountDownLatch(1);
    CountDownLatch testClosed = new CountDownLatch(1);
    AtomicReference<AgentSpan> span = new AtomicReference<>();
    TestWindow handed = new TestWindow();
    Map<String, BitSet> testLines;
    Map<String, BitSet> handedLines;
    try {
      // created while the handed window owns the code of this thread, so it is handed that window
      Thread thread =
          new Thread(() -> {
            await(opened);
            try (ContextScope scope = tracer.activateSpan(span.get())) {
              run(loader, 0);
              ranForTest.countDown();
              await(testClosed);
              // the scope is still active, but the window of its test closed
              run(loader, 1);
            }
          });
      thread.start();
      TestWindow test = new TestWindow();
      span.set(test.startTestSpan(tracer));
      opened.countDown();
      await(ranForTest);
      span.get().finish();
      testLines = test.closeAndCollect();
      testClosed.countDown();
      join(thread);
    } finally {
      handedLines = handed.closeAndCollect();
    }

    assertEquals(WORKER_LINES.get(0), testLines);
    assertEquals(WORKER_LINES.get(1), handedLines);
    assertTrue(sharedLines(loader).isEmpty());
  }

  @Test
  void aThreadWhoseOwnWindowClosesFollowsItsContextAgain() {
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);
    CountDownLatch opened = new CountDownLatch(1);
    AtomicReference<AgentSpan> span = new AtomicReference<>();
    AtomicReference<Map<String, BitSet>> ownLines = new AtomicReference<>();
    // created before the windows open, so it is handed none
    Thread thread =
        new Thread(() -> {
          await(opened);
          try (ContextScope scope = tracer.activateSpan(span.get())) {
            run(loader, 0);
            TestWindow own = new TestWindow();
            run(loader, 1);
            ownLines.set(own.closeAndCollect());
            run(loader, 2);
          }
        });
    thread.start();
    TestWindow test = new TestWindow();
    span.set(test.startTestSpan(tracer));
    Map<String, BitSet> testLines;
    try {
      opened.countDown();
      join(thread);
    } finally {
      span.get().finish();
      testLines = test.closeAndCollect();
    }

    assertEquals(union(WORKER_LINES.get(0), WORKER_LINES.get(2)), testLines);
    assertEquals(WORKER_LINES.get(1), ownLines.get());
    assertTrue(sharedLines(loader).isEmpty());
  }
}
