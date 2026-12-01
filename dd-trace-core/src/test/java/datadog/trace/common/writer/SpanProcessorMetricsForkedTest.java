package datadog.trace.common.writer;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.api.sampling.PrioritySampling.SAMPLER_DROP;
import static datadog.trace.api.sampling.PrioritySampling.USER_DROP;
import static datadog.trace.api.sampling.PrioritySampling.USER_KEEP;
import static datadog.trace.common.writer.ddagent.Prioritization.FAST_LANE;
import static java.util.Collections.emptyList;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.agent.test.utils.OtelMetricCollector;
import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.api.Config;
import datadog.trace.common.sampling.SingleSpanSampler;
import datadog.trace.common.writer.ddagent.PrioritizationStrategy.PublishResult;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.CompositeHealthMetrics;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.common.OtlpSender;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

/**
 * The span processor metrics of the Datadog Agent and intake writers. Its own JVM: the queue
 * metrics follow the one running processor, which another test's writer would replace, and report 0
 * while none runs. Cumulative temporality makes {@code processed} report totals; the tests compare
 * totals before and after.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "cumulative")
class SpanProcessorMetricsForkedTest extends DDCoreJavaSpecification {
  private static final String CAPACITY = "otel.sdk.processor.span.queue.capacity";
  private static final String SIZE = "otel.sdk.processor.span.queue.size";
  private static final String PROCESSED = "otel.sdk.processor.span.processed";
  private static final String QUEUE_FULL = "queue_full";
  private static final String ALREADY_SHUTDOWN = "already_shutdown";
  private static final String[] OUTCOMES = {null, QUEUE_FULL, ALREADY_SHUTDOWN};

  private final HealthMetrics otel = otelSink();

  /** Stands in for the DD health metrics, to check they still see every drop. */
  private final HealthMetrics dd = mock(HealthMetrics.class);

  private final HealthMetrics sink = new CompositeHealthMetrics(dd, otel);

  @Test
  void queueMetricsFollowTheRunningProcessor() throws InterruptedException {
    CountDownLatch dispatching = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    PayloadDispatcher dispatcher = mock(PayloadDispatcher.class);
    doAnswer(
            invocation -> {
              dispatching.countDown();
              release.await();
              return null;
            })
        .when(dispatcher)
        .addTrace(any());
    TraceProcessingWorker worker = worker(1024, dispatcher, null);
    DDAgentWriter writer = writer(worker, dispatcher);
    assertNoQueue(collect()); // no processor runs before start

    writer.start();
    try {
      OtelMetricCollector started = collect();
      assertEquals(1024L, onlyValue(started, CAPACITY));
      assertEquals(0L, onlyValue(started, SIZE));
      assertEquals("{chunk}", started.descriptors.get(CAPACITY).getUnit().toString());
      assertEquals("{chunk}", started.descriptors.get(SIZE).getUnit().toString());
      DataPointEntry capacity = started.points(CAPACITY).get(0);
      assertEquals("datadog_trace_processor", capacity.attrs.get("otel.component.type"));
      assertEquals("datadog_trace_processor/0", capacity.attrs.get("otel.component.name"));

      // the serializer holds the first chunk, so the next three wait in the queue
      writer.write(trace(USER_KEEP, 1));
      assertTrue(dispatching.await(10, SECONDS));
      for (int i = 0; i < 3; i++) {
        writer.write(trace(USER_KEEP, 2));
      }
      OtelMetricCollector queued = collect();
      assertEquals(3L, onlyValue(queued, SIZE));
      assertEquals(1024L, onlyValue(queued, CAPACITY));

      release.countDown();
      await(() -> worker.getPrimaryQueue().isEmpty());
      assertEquals(0L, onlyValue(collect(), SIZE));
    } finally {
      release.countDown();
      writer.close();
    }

    assertNoQueue(collect()); // no processor runs after close
  }

  /**
   * The capacity is the queue's real one: it rounds the requested capacity up to a power of two.
   */
  @Test
  void capacityIsTheQueueRealCapacity() {
    DDAgentWriter writer = writer(worker(1000, mock(PayloadDispatcher.class), null), null);
    writer.start();
    try {
      assertEquals(1024L, onlyValue(collect(), CAPACITY));
    } finally {
      writer.close();
    }
  }

  /** A processor stopping after a newer one started leaves the newer one's queue reported. */
  @Test
  void aStaleStopKeepsTheNewerQueue() {
    IntSupplier older = () -> 5;
    IntSupplier newer = () -> 7;
    otel.onProcessorQueueStart(512, older);
    otel.onProcessorQueueStart(1024, newer);
    try {
      otel.onProcessorQueueStop(older);
      OtelMetricCollector metrics = collect();
      assertEquals(7L, onlyValue(metrics, SIZE));
      assertEquals(1024L, onlyValue(metrics, CAPACITY));
    } finally {
      otel.onProcessorQueueStop(newer);
    }
    assertNoQueue(collect());
  }

  /**
   * Successes are the spans handed to the dispatcher from the primary queue: kept chunks, and the
   * spans single-span sampling keeps from a sampled-out chunk. The secondary queue also feeds the
   * dispatcher, for client-side stats only, so its spans are not counted.
   */
  @Test
  void processedCountsTheSpansHandedToTheDispatcher() {
    AtomicInteger dispatched = new AtomicInteger();
    PayloadDispatcher dispatcher = mock(PayloadDispatcher.class);
    doAnswer(
            invocation -> {
              dispatched.addAndGet(invocation.<List<?>>getArgument(0).size());
              return null;
            })
        .when(dispatcher)
        .addTrace(any());
    SingleSpanSampler sampler = mock(SingleSpanSampler.class);
    List<DDSpan> sampledOut = trace(SAMPLER_DROP, 3);
    when(sampler.setSamplingPriority(sampledOut.get(0))).thenReturn(true);
    TraceProcessingWorker worker = worker(1024, dispatcher, sampler);
    DDAgentWriter writer = writer(worker, dispatcher);
    long[] before = processed();

    writer.start();
    try {
      writer.write(trace(USER_KEEP, 2));
      writer.write(trace(USER_KEEP, 3));
      writer.write(sampledOut);
      // 2 + 3 kept, 1 kept by single-span sampling, 2 unsampled through the secondary queue
      await(() -> dispatched.get() == 8);
      writer.flush();
    } finally {
      writer.close();
    }

    assertEquals(8, dispatched.get());
    assertProcessed(before, 6, 0, 0);
  }

  /** A write onto a full primary queue drops the trace as {@code queue_full}. */
  @Test
  void aFullPrimaryQueueCountsQueueFull() {
    // never started, so nothing drains the queue of 2
    TraceProcessingWorker worker = worker(2, mock(PayloadDispatcher.class), null);
    DDAgentWriter writer = writer(worker, mock(PayloadDispatcher.class));
    long[] before = processed();

    writer.write(trace(USER_KEEP, 1));
    writer.write(trace(USER_KEEP, 1));
    writer.write(trace(USER_KEEP, 4));

    assertProcessed(before, 0, 4, 0);
    verify(dd).onFailedPublish(USER_KEEP, 4);
  }

  /** Single-span sampling counts only the sampled spans it couldn't re-queue as queue_full. */
  @Test
  void aFullQueueForReQueuedSampledSpansCountsTheSampledSpans() throws InterruptedException {
    BlockingQueue<Object> primaryQueue = new ArrayBlockingQueue<>(1);
    primaryQueue.offer(emptyList());
    SingleSpanSampler sampler = mock(SingleSpanSampler.class);
    List<DDSpan> trace = trace(SAMPLER_DROP, 3);
    when(sampler.setSamplingPriority(trace.get(0))).thenReturn(true);
    when(sampler.setSamplingPriority(trace.get(1))).thenReturn(true);
    CountDownLatch handled = new CountDownLatch(1);
    SpanSamplingWorker worker =
        new SpanSamplingWorker.DefaultSpanSamplingWorker(
            10, primaryQueue, new ArrayBlockingQueue<>(10), sampler, sink, () -> false) {
          @Override
          protected void afterOnEvent() {
            handled.countDown();
          }
        };
    long[] before = processed();

    worker.start();
    try {
      assertTrue(worker.getSpanSamplingQueue().offer(trace));
      assertTrue(handled.await(10, SECONDS));
    } finally {
      worker.close();
    }

    assertProcessed(before, 0, 2, 0);
    verify(dd).onFailedPublish(SAMPLER_DROP, 3);
  }

  /**
   * A write after close counts as {@code already_shutdown} only for traces an open writer would
   * have queued: sampled-out traces are sampling drops, and empty traces are nothing.
   */
  @Test
  void aWriteAfterCloseCountsAlreadyShutdownForKeptTraces() {
    DDAgentWriter writer = writer(worker(1024, mock(PayloadDispatcher.class), null), null);
    writer.start();
    writer.close();
    long[] before = processed();

    writer.write(trace(USER_KEEP, 2));
    writer.write(trace(SAMPLER_DROP, 3));
    writer.write(trace(USER_DROP, 1));
    List<DDSpan> forceKept = trace(USER_DROP, 5);
    when(forceKept.get(0).isForceKeep()).thenReturn(true);
    writer.write(forceKept);
    writer.write(emptyList());

    assertProcessed(before, 0, 0, 7);
    verify(dd, times(5)).onFailedPublish(anyInt(), anyInt());
  }

  /** Sampling drops leave {@code processed} alone; the DD health metrics still count them. */
  @TableTest({
    "scenario                          | publishResult                      ",
    "dropped by policy                 | DROPPED_BY_POLICY                  ",
    "sampled out, queue full           | DROPPED_BUFFER_OVERFLOW_SAMPLED_OUT",
    "single span candidate, queue full | DROPPED_BUFFER_OVERFLOW_SINGLE_SPAN"
  })
  void samplingDropsAreNotProcessed(PublishResult publishResult) {
    TraceProcessingWorker worker = mock(TraceProcessingWorker.class);
    when(worker.publish(any(), anyInt(), any())).thenReturn(publishResult);
    DDAgentWriter writer = writer(worker, mock(PayloadDispatcher.class));
    long[] before = processed();

    writer.write(trace(SAMPLER_DROP, 3));

    assertProcessed(before, 0, 0, 0);
    verify(dd).onFailedPublish(eq((int) SAMPLER_DROP), eq(3));
  }

  /** The OTLP writer passes {@code HealthMetrics.NO_OP} until it is wired to the tracer's. */
  @Test
  void otlpWriterRecordsNothingByDefault() {
    long[] before = processed();
    OtlpWriter writer = OtlpWriter.builder().sender(mock(OtlpSender.class)).build();
    writer.start();
    try {
      writer.write(trace(USER_KEEP, 2));
      assertNoQueue(collect());
    } finally {
      writer.close();
    }
    writer.write(trace(USER_KEEP, 2));

    assertProcessed(before, 0, 0, 0);
  }

  private TraceProcessingWorker worker(
      int capacity, PayloadDispatcher dispatcher, SingleSpanSampler sampler) {
    return new TraceProcessingWorker(
        capacity, sink, dispatcher, () -> false, FAST_LANE, -1, MILLISECONDS, sampler);
  }

  private DDAgentWriter writer(TraceProcessingWorker worker, PayloadDispatcher dispatcher) {
    return new DDAgentWriter(
        worker,
        dispatcher == null ? mock(PayloadDispatcher.class) : dispatcher,
        sink,
        1,
        SECONDS,
        false);
  }

  /** A trace of {@code spans} mocked spans whose sampling priority is {@code priority}. */
  private static List<DDSpan> trace(int priority, int spans) {
    List<DDSpan> trace = new ArrayList<>(spans);
    for (int i = 0; i < spans; i++) {
      DDSpan span = mock(DDSpan.class);
      when(span.samplingPriority()).thenReturn(priority);
      trace.add(span);
    }
    return trace;
  }

  private static HealthMetrics otelSink() {
    Config config = mock(Config.class);
    when(config.isOtelSdkSelfMonitoringMetricsActive()).thenReturn(true);
    HealthMetrics sink = OtelSdkSelfMonitoring.healthMetrics(config);
    assertNotNull(sink);
    return sink;
  }

  /** The {@code processed} totals: success, {@code queue_full}, {@code already_shutdown}. */
  private static long[] processed() {
    OtelMetricCollector metrics = collect();
    assertEquals("{span}", metrics.descriptors.get(PROCESSED).getUnit().toString());
    List<DataPointEntry> points = metrics.points(PROCESSED);
    assertEquals(OUTCOMES.length, points.size(), "processed reports every outcome");
    long[] totals = new long[OUTCOMES.length];
    for (int i = 0; i < OUTCOMES.length; i++) {
      String outcome = OUTCOMES[i];
      List<DataPointEntry> matching =
          points.stream()
              .filter(p ->
                  outcome == null
                      ? !p.attrs.containsKey("error.type")
                      : outcome.equals(p.attrs.get("error.type")))
              .collect(toList());
      assertEquals(1, matching.size(), "processed points with error.type=" + outcome);
      DataPointEntry point = matching.get(0);
      assertEquals("datadog_trace_processor", point.attrs.get("otel.component.type"));
      assertEquals("datadog_trace_processor/0", point.attrs.get("otel.component.name"));
      totals[i] = point.value.longValue();
    }
    return totals;
  }

  private static void assertProcessed(
      long[] before, long success, long queueFull, long alreadyShutdown) {
    long[] after = processed();
    assertEquals(success, after[0] - before[0], "processed successes");
    assertEquals(queueFull, after[1] - before[1], "processed with error.type=queue_full");
    assertEquals(
        alreadyShutdown, after[2] - before[2], "processed with error.type=already_shutdown");
  }

  /** With no processor running, both queue metrics report 0. */
  private static void assertNoQueue(OtelMetricCollector metrics) {
    assertEquals(0L, onlyValue(metrics, CAPACITY));
    assertEquals(0L, onlyValue(metrics, SIZE));
  }

  private static long onlyValue(OtelMetricCollector metrics, String metric) {
    List<DataPointEntry> points = metrics.points(metric);
    assertEquals(1, points.size(), metric + " points");
    return points.get(0).value.longValue();
  }

  private static void await(BooleanSupplier condition) {
    long deadline = System.nanoTime() + SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "timed out");
      Thread.yield();
    }
  }
}
