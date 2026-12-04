package completablefuture;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.TestProfilingContextIntegration;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CPA edges into tasks that are already running: the sink edge into the root when another task
 * finishes the local root span, and the edges of a blocking wait. Uses a tracer whose engine has
 * the scope manager's thread hooks bound. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class LogicalTaskWaitAndSinkForkedTest extends AbstractInstrumentationTest {
  private static final int ROOT = 1;
  private static final long WORK_MILLIS = 50;
  private static final RecordingIntegration PROFILING = new RecordingIntegration();

  private ExecutorService executor;
  private ExecutorService stageExecutor;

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
  void startPools() {
    PROFILING.reset();
    AtomicInteger threads = new AtomicInteger();
    executor =
        Executors.newFixedThreadPool(
            4, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
    stageExecutor =
        Executors.newFixedThreadPool(
            2, r -> new Thread(r, "stage-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void stopPools() {
    executor.shutdownNow();
    stageExecutor.shutdownNow();
  }

  @Test
  void asyncRootFinishedByAnInlineCallbackGetsItsSinkEdgeFromTheStage() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<Integer> done;
    try (ContextScope ignored = activateSpan(root)) {
      done =
          CompletableFuture.supplyAsync(await(release), executor)
              .thenApplyAsync(String::length, stageExecutor)
              .whenComplete(new RootFinisher(root));
    }
    release.countDown();
    done.get(10, SECONDS);
    PROFILING.awaitSegmentsQuiet();

    // tasks: 2 supplier, 3 stage, 4 whenComplete callback run inline by the stage's thread
    assertEquals(3, PROFILING.edgesOfKind(FORK).size(), "the trace is sampled");
    assertEquals(
        listOf(edge(2, 3, COMPLETE), edge(3, 4, COMPLETE), edge(3, ROOT, COMPLETE)),
        PROFILING.edgesOfKind(COMPLETE));
    assertEquals("stage-pool-", PROFILING.poolOf(3));
    assertEquals(2, PROFILING.segmentsOf(3).size(), "the callback splits the stage");
    assertEquals(1, PROFILING.anchors());
  }

  @Test
  void rootFinishedInsideAPoolTaskGetsItsSinkEdgeFromThatTask() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<Void> done;
    try (ContextScope ignored = activateSpan(root)) {
      done = CompletableFuture.runAsync(new RootFinisher(root), executor);
    }
    done.get(10, SECONDS);
    PROFILING.awaitSegmentsQuiet();

    assertEquals(listOf(edge(ROOT, 2, FORK)), PROFILING.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesInto(ROOT));
    long edgeTicks = PROFILING.edgeTicks(2, ROOT);
    long[] task = PROFILING.segmentsOf(2).get(0);
    assertTrue(edgeTicks >= PROFILING.anchorEndTicks(), "stamped when the root finished");
    assertTrue(edgeTicks > task[0] && edgeTicks < task[1], "while the task ran");
  }

  @Test
  void rootFinishedByACallbackOfAFutureCompletedInAPoolTaskCreditsThePoolTask() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<Object> promise = new CompletableFuture<>();
    Future<?> job;
    try (ContextScope ignored = activateSpan(root)) {
      promise.whenComplete(new RootFinisher(root)); // task 2
      job = executor.submit(() -> promise.complete("v"));
    }
    job.get(10, SECONDS);
    PROFILING.awaitSegmentsQuiet();

    List<List<Long>> sinkEdges = PROFILING.edgesInto(ROOT);
    assertEquals(1, sinkEdges.size(), "edges: " + PROFILING.edges());
    long from = sinkEdges.get(0).get(0);
    assertNotEquals(2L, from, "not the callback, which ran nested in the job");
    assertEquals("cpa-pool-", PROFILING.poolOf((int) from));
    assertEquals((long) COMPLETE, sinkEdges.get(0).get(2));
  }

  @Test
  void rootFinishedOnItsOwnThreadHasNoSinkEdge() {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      root.finish();
    }

    assertEquals(1, PROFILING.anchors());
    assertTrue(PROFILING.edges().isEmpty(), "edges: " + PROFILING.edges());
  }

  @Test
  void blockingAllOfJoinSplitsTheRootSegmentAndJoinsEveryInputAtWake() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<?>[] inputs = {
        CompletableFuture.supplyAsync(sleepAfter(release), executor),
        CompletableFuture.supplyAsync(sleepAfter(release), executor),
        CompletableFuture.supplyAsync(sleepAfter(release), executor)
      };
      CompletableFuture<Void> joined = CompletableFuture.allOf(inputs);
      // a cold JVM can take longer than the work to build the join: start it only now
      release.countDown();
      joined.join();
    }
    root.finish();
    PROFILING.awaitSegmentsQuiet();

    assertEquals(3, PROFILING.edgesOfKind(FORK).size(), "the trace is sampled");
    assertEquals(
        listOf(edge(2, ROOT, JOIN_AND), edge(3, ROOT, JOIN_AND), edge(4, ROOT, JOIN_AND)),
        PROFILING.edgesInto(ROOT));
    assertWaitSplitsTheRootAround(2, 3, 4);
    assertEquals(
        listOf("suspend", "resume"),
        PROFILING.waitsOn(Thread.currentThread().getName()),
        "a sampled waiter is uncounted too");
  }

  @Test
  void blockingGetOfOneFutureGivesOneCompleteEdge() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture.supplyAsync(sleep(), executor).get(10, SECONDS);
    }
    root.finish();
    PROFILING.awaitSegmentsQuiet();

    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesInto(ROOT));
    assertWaitSplitsTheRootAround(2);
  }

  @Test
  void blockingFutureTaskGetGivesACompleteEdgeFromItsTask() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      executor.submit(() -> sleep().get()).get(10, SECONDS);
    }
    root.finish();
    PROFILING.awaitSegmentsQuiet();

    assertEquals(listOf(edge(ROOT, 2, FORK)), PROFILING.edgesOfKind(FORK));
    assertEquals(listOf(edge(2, ROOT, COMPLETE)), PROFILING.edgesInto(ROOT));
    assertWaitSplitsTheRootAround(2);
    assertEquals(listOf("suspend", "resume"), PROFILING.waitsOn(Thread.currentThread().getName()));
  }

  @Test
  void cancelledFutureTaskGetGivesNoEdgeButStillReopensTheSegment() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<Future<String>> blocked = new AtomicReference<>();
    // started outside the trace, so that it is no task of it
    Thread canceller =
        new Thread(() -> {
          while (blocked.get() == null) {
            Thread.yield();
          }
          sleep().get();
          blocked.get().cancel(true);
        });
    canceller.start();
    AgentSpan root = startSpan("test", "root.op");
    boolean cancelled = false;
    try (ContextScope ignored = activateSpan(root)) {
      blocked.set(executor.submit(() -> await(release).get()));
      try {
        blocked.get().get(10, SECONDS);
      } catch (CancellationException expected) {
        cancelled = true;
      }
    }
    canceller.join();
    root.finish();
    release.countDown();
    PROFILING.awaitSegmentsQuiet();

    assertTrue(cancelled);
    assertEquals(listOf(edge(ROOT, 2, FORK)), PROFILING.edgesOfKind(FORK));
    assertTrue(PROFILING.edgesInto(ROOT).isEmpty(), "edges: " + PROFILING.edges());
    assertEquals(2, PROFILING.segmentsOf(ROOT).size(), "reopened after the get threw");
  }

  @Test
  void joinOfACompletedFutureNeitherSplitsNorLinks() throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<String> done = CompletableFuture.supplyAsync(() -> "v", executor);
      long deadline = System.nanoTime() + SECONDS.toNanos(10);
      while (!done.isDone() && System.nanoTime() < deadline) {
        Thread.yield();
      }
      done.join();
    }
    root.finish();

    assertEquals(1, PROFILING.edgesOfKind(FORK).size(), "the trace is sampled");
    assertTrue(PROFILING.edgesInto(ROOT).isEmpty(), "edges: " + PROFILING.edges());
    assertEquals(1, PROFILING.segmentsOf(ROOT).size());
  }

  @Test
  void waitOutsideAnySampledTaskIsUntouched() throws Exception {
    AgentSpan root = startSpan("test", "root.op"); // keeps a sampled trace live meanwhile
    Thread outside =
        new Thread(() -> CompletableFuture.supplyAsync(sleep(), executor).join(), "cpa-outside");
    outside.start();
    outside.join(SECONDS.toMillis(10));
    root.finish();

    assertTrue(PROFILING.edges().isEmpty(), "edges: " + PROFILING.edges());
    assertTrue(PROFILING.idsOn("cpa-outside").isEmpty(), "no profiler call on that thread");
    assertTrue(PROFILING.waitsOn("cpa-outside").isEmpty(), "an untraced waiter stays counted");
    assertEquals(1, PROFILING.anchors());
  }

  /**
   * The root's first segment ends when it parks and the second starts after every input's edge; an
   * edge takes the last tick read, so it may equal the park's.
   */
  private static void assertWaitSplitsTheRootAround(int... inputs) {
    List<long[]> rootSegments = PROFILING.segmentsOf(ROOT);
    assertEquals(2, rootSegments.size(), "one root segment before the wait, one after");
    long parked = rootSegments.get(0)[1];
    long reopened = rootSegments.get(1)[0];
    for (int input : inputs) {
      long edgeTicks = PROFILING.edgeTicks(input, ROOT);
      List<long[]> inputSegments = PROFILING.segmentsOf(input);
      assertEquals(1, inputSegments.size());
      assertTrue(edgeTicks >= parked, "edge from " + input + " stamped at wake: " + PROFILING);
      assertTrue(edgeTicks >= inputSegments.get(0)[0], "after its input started: " + PROFILING);
      assertTrue(edgeTicks < reopened, "before the root's segment reopens: " + PROFILING);
    }
  }

  private static Supplier<String> sleepAfter(CountDownLatch release) {
    Supplier<String> sleep = sleep();
    return () -> {
      awaitRelease(release);
      return sleep.get();
    };
  }

  private static Supplier<String> await(CountDownLatch release) {
    return () -> {
      awaitRelease(release);
      return "v";
    };
  }

  /**
   * Waits for {@code release} without parking: a park that a sampled task ends (here the root's
   * {@code countDown}) splits the waiting task's segment and links it to that task, which these
   * tests do not model.
   */
  private static void awaitRelease(CountDownLatch release) {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (release.getCount() > 0 && System.nanoTime() < deadline) {
      Thread.yield();
    }
  }

  private static Supplier<String> sleep() {
    return () -> {
      try {
        MILLISECONDS.sleep(WORK_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "v";
    };
  }

  private static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  @SafeVarargs
  private static <T> List<T> listOf(T... values) {
    List<T> list = new ArrayList<>();
    for (T value : values) {
      list.add(value);
    }
    return list;
  }

  /** Finishes the root span; a class, since test class signatures must not name AgentSpan. */
  static final class RootFinisher implements Runnable, BiConsumer<Object, Throwable> {
    private final AgentSpan root;

    RootFinisher(AgentSpan root) {
      this.root = root;
    }

    @Override
    public void run() {
      root.finish();
    }

    @Override
    public void accept(Object value, Throwable error) {
      root.finish();
    }
  }

  /** Records CPA events; every tick read returns the next tick, and an edge takes the last one. */
  static final class RecordingIntegration extends TestProfilingContextIntegration {
    private final AtomicLong ticks = new AtomicLong();
    private final Map<String, List<Integer>> ids = new ConcurrentHashMap<>();
    // "suspend" / "resume" wait hook calls per thread name
    private final Map<String, List<String>> waits = new ConcurrentHashMap<>();
    // per edge: from, to, kind, ticks
    private final List<long[]> edges = new ArrayList<>();
    // per segment: startTicks, endTicks, taskId
    private final List<long[]> segments = new ArrayList<>();
    private final List<String> pools = new ArrayList<>();
    private final List<Long> anchorEnds = new ArrayList<>();
    private volatile long lastSegmentNanos;
    private volatile boolean tracedWaitsEnabled;
    // per traced wait: state, elapsedNanos, blocker, unblockingSpanId, blockedTaskId,
    // unblockingTaskId
    private final List<long[]> tracedWaits = new ArrayList<>();

    private final LogicalTaskSink sink =
        new LogicalTaskSink() {
          @Override
          public long currentTicks() {
            return ticks.incrementAndGet();
          }

          @Override
          public void setCurrentTaskId(int taskId) {
            ids.computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
                .add(taskId);
          }

          @Override
          public void suspendActiveRoot() {
            waits
                .computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
                .add("suspend");
          }

          @Override
          public void resumeActiveRoot() {
            waits
                .computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
                .add("resume");
          }

          @Override
          public void recordLogicalTask(
              long localRootSpanId,
              long spanId,
              int taskId,
              String taskType,
              String poolId,
              long readyTicks,
              long startTicks,
              long endTicks,
              byte flags) {
            synchronized (RecordingIntegration.this) {
              if ((flags & LogicalTaskSink.ANCHOR) != 0) {
                anchorEnds.add(endTicks);
              } else {
                segments.add(new long[] {startTicks, endTicks, taskId});
                pools.add(poolId);
              }
              lastSegmentNanos = System.nanoTime();
            }
          }

          @Override
          public void recordLogicalEdge(
              long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
            synchronized (RecordingIntegration.this) {
              edges.add(new long[] {fromTaskId, toTaskId, kind, ticks.get()});
            }
          }
        };

    @Override
    public LogicalTaskSink logicalTaskSink() {
      return sink;
    }

    void tracedWaitsEnabled(boolean enabled) {
      tracedWaitsEnabled = enabled;
    }

    @Override
    public boolean isTracedTaskBlockEnabled() {
      return tracedWaitsEnabled;
    }

    @Override
    public boolean recordTracedTaskBlock(
        int state,
        long elapsedNanos,
        long blocker,
        long unblockingSpanId,
        int blockedTaskId,
        int unblockingTaskId) {
      synchronized (this) {
        tracedWaits.add(
            new long[] {
              state, elapsedNanos, blocker, unblockingSpanId, blockedTaskId, unblockingTaskId
            });
      }
      return true;
    }

    synchronized List<long[]> tracedWaits() {
      return new ArrayList<>(tracedWaits);
    }

    synchronized void reset() {
      tracedWaits.clear();
      ids.clear();
      waits.clear();
      edges.clear();
      segments.clear();
      pools.clear();
      anchorEnds.clear();
    }

    synchronized List<List<Long>> edges() {
      List<List<Long>> all = new ArrayList<>();
      for (long[] e : edges) {
        all.add(edge((int) e[0], (int) e[1], (byte) e[2]));
      }
      return all;
    }

    synchronized List<List<Long>> edgesOfKind(byte kind) {
      List<List<Long>> matching = new ArrayList<>();
      for (long[] e : edges) {
        if (e[2] == kind) {
          matching.add(edge((int) e[0], (int) e[1], kind));
        }
      }
      return matching;
    }

    /** Returns the completion and join edges into {@code taskId}, without FORK edges. */
    synchronized List<List<Long>> edgesInto(int taskId) {
      List<List<Long>> matching = new ArrayList<>();
      for (long[] e : edges) {
        if (e[1] == taskId && e[2] != FORK) {
          matching.add(edge((int) e[0], (int) e[1], (byte) e[2]));
        }
      }
      return matching;
    }

    synchronized long edgeTicks(int from, int to) {
      for (long[] e : edges) {
        if (e[0] == from && e[1] == to && e[2] != FORK) {
          return e[3];
        }
      }
      throw new AssertionError("no edge " + from + " -> " + to + " in " + edges());
    }

    @Override
    public synchronized String toString() {
      StringBuilder events = new StringBuilder("edges (from, to, kind, ticks)");
      for (long[] e : edges) {
        events.append(' ').append(Arrays.toString(e));
      }
      events.append(", segments (start, end, task)");
      for (long[] segment : segments) {
        events.append(' ').append(Arrays.toString(segment));
      }
      return events.toString();
    }

    synchronized long anchorEndTicks() {
      assertEquals(1, anchorEnds.size());
      return anchorEnds.get(0);
    }

    synchronized int anchors() {
      return anchorEnds.size();
    }

    synchronized List<long[]> segmentsOf(int taskId) {
      List<long[]> matching = new ArrayList<>();
      for (long[] segment : segments) {
        if (segment[2] == taskId) {
          matching.add(segment);
        }
      }
      return matching;
    }

    synchronized String poolOf(int taskId) {
      for (int i = 0; i < segments.size(); i++) {
        if (segments.get(i)[2] == taskId) {
          return pools.get(i);
        }
      }
      return null;
    }

    List<String> waitsOn(String thread) {
      List<String> recorded = waits.get(thread);
      return recorded != null ? new ArrayList<>(recorded) : new ArrayList<>();
    }

    List<Integer> idsOn(String thread) {
      List<Integer> recorded = ids.get(thread);
      return recorded != null ? new ArrayList<>(recorded) : new ArrayList<>();
    }

    void awaitSegmentsQuiet() throws InterruptedException {
      Thread.sleep(100);
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && System.nanoTime() - lastSegmentNanos < SECONDS.toNanos(1) / 5) {
        Thread.sleep(20);
      }
    }
  }
}
