package datadog.trace.common.writer;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.api.sampling.PrioritySampling.SAMPLER_DROP;
import static datadog.trace.api.sampling.PrioritySampling.USER_DROP;
import static datadog.trace.api.sampling.PrioritySampling.USER_KEEP;
import static datadog.trace.common.writer.ddagent.Prioritization.FAST_LANE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.agent.test.utils.OtelMetricCollector;
import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.api.Config;
import datadog.trace.common.sampling.SingleSpanSampler;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.common.OtlpSender;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;

/**
 * The span processor metrics, through the OTel metric registry. How each drop maps to the hooks is
 * covered by the writer and span sampling worker tests. Its own JVM: the queue metrics follow the
 * one running processor. Cumulative temporality makes {@code processed} report totals, which the
 * tests compare before and after.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "cumulative")
class SpanProcessorMetricsForkedTest extends DDCoreJavaSpecification {
  private static final String CAPACITY = "otel.sdk.processor.span.queue.capacity";
  private static final String SIZE = "otel.sdk.processor.span.queue.size";
  private static final String PROCESSED = "otel.sdk.processor.span.processed";
  private static final String QUEUE_FULL = "queue_full";
  private static final String ALREADY_SHUTDOWN = "already_shutdown";

  private final HealthMetrics sink = otelSink();

  /** Capacity, size, units and identity, while the processor runs and after it closes. */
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
    // the queue rounds the requested capacity up to a power of two
    TraceProcessingWorker worker = worker(1000, dispatcher, null);
    DDAgentWriter writer = writer(worker, dispatcher);
    assertQueue(collect(), 0, 0); // no processor runs before start

    writer.start();
    try {
      OtelMetricCollector started = collect();
      assertQueue(started, 1024, 0);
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
      assertQueue(collect(), 1024, 3);
    } finally {
      release.countDown();
      writer.close();
    }
    assertQueue(collect(), 0, 0); // no processor runs after close
  }

  /** A processor stopping after a newer one started leaves the newer one's queue reported. */
  @Test
  void aStaleStopKeepsTheNewerQueue() {
    IntSupplier older = () -> 5;
    IntSupplier newer = () -> 7;
    sink.onProcessorQueueStart(512, older);
    sink.onProcessorQueueStart(1024, newer);
    try {
      sink.onProcessorQueueStop(older);
      assertQueue(collect(), 1024, 7);
    } finally {
      sink.onProcessorQueueStop(newer);
    }
  }

  /**
   * Successes are the spans leaving the primary queue for the dispatcher: kept chunks, and the
   * spans single-span sampling keeps from a sampled-out chunk. The secondary queue also feeds the
   * dispatcher, for client-side stats only, and is not counted.
   */
  @Test
  void processedCountsTheSpansLeavingThePrimaryQueue() {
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
    DDAgentWriter writer = writer(worker(1024, dispatcher, sampler), dispatcher);
    Map<String, Long> before = processed();

    writer.start();
    try {
      writer.write(trace(USER_KEEP, 2));
      writer.write(trace(USER_KEEP, 3));
      writer.write(sampledOut);
      // 2 + 3 kept, 1 kept by single-span sampling, 2 unsampled through the secondary queue
      await(() -> dispatched.get() == 8);
    } finally {
      writer.close();
    }
    assertProcessed(before, 6, 0, 0);
  }

  /**
   * A full primary queue drops as {@code queue_full}. A write after close drops as {@code
   * already_shutdown}, only for traces an open writer would have queued: sampled-out traces are
   * sampling drops.
   */
  @Test
  void dropsAreProcessedWithTheirErrorType() {
    // never started, so nothing drains the queue of 2
    DDAgentWriter writer = writer(worker(2, mock(PayloadDispatcher.class), null), null);
    Map<String, Long> before = processed();

    writer.write(trace(USER_KEEP, 1));
    writer.write(trace(USER_KEEP, 1));
    writer.write(trace(USER_KEEP, 4)); // queue full
    writer.close();
    writer.write(trace(USER_KEEP, 2));
    writer.write(trace(SAMPLER_DROP, 3)); // sampling drop, not counted
    List<DDSpan> forceKept = trace(USER_DROP, 5);
    when(forceKept.get(0).isForceKeep()).thenReturn(true);
    writer.write(forceKept);

    assertProcessed(before, 0, 4, 7);
  }

  /** The OTLP writer reports the processor of the sink it is given, like the other writers. */
  @Test
  void otlpWriterReportsItsProcessor() {
    OtlpSender sender = mock(OtlpSender.class);
    when(sender.send(any())).thenReturn(RemoteApi.Response.success(200));
    Map<String, Long> before = processed();
    OtlpWriter writer = OtlpWriter.builder().sender(sender).healthMetrics(sink).build();
    writer.start();
    try {
      assertQueue(collect(), 1024, 0);
      writer.write(trace(USER_KEEP, 2));
      writer.flush();
    } finally {
      writer.close();
    }
    assertQueue(collect(), 0, 0);
    assertProcessed(before, 2, 0, 0);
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
    return OtelSdkSelfMonitoring.healthMetrics(config);
  }

  /** The {@code processed} totals by {@code error.type}; success is the {@code null} key. */
  private static Map<String, Long> processed() {
    OtelMetricCollector metrics = collect();
    assertEquals("{span}", metrics.descriptors.get(PROCESSED).getUnit().toString());
    Map<String, Long> totals = new HashMap<>();
    for (DataPointEntry point : metrics.points(PROCESSED)) {
      totals.put((String) point.attrs.get("error.type"), point.value.longValue());
    }
    assertEquals(3, totals.size(), "processed reports every outcome: " + totals);
    return totals;
  }

  private static void assertProcessed(
      Map<String, Long> before, long success, long queueFull, long alreadyShutdown) {
    Map<String, Long> after = processed();
    assertEquals(success, after.get(null) - before.get(null), "successes");
    assertEquals(queueFull, after.get(QUEUE_FULL) - before.get(QUEUE_FULL), QUEUE_FULL);
    assertEquals(
        alreadyShutdown,
        after.get(ALREADY_SHUTDOWN) - before.get(ALREADY_SHUTDOWN),
        ALREADY_SHUTDOWN);
  }

  private static void assertQueue(OtelMetricCollector metrics, long capacity, long size) {
    assertEquals(capacity, onlyValue(metrics, CAPACITY), CAPACITY);
    assertEquals(size, onlyValue(metrics, SIZE), SIZE);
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
