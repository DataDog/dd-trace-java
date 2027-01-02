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
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.common.OtlpSender;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The span processor metrics, through the OTel metric registry. How each drop maps to the hooks is
 * covered by the writer and span sampling worker tests. Its own JVM: the queue size reads the span
 * budgets registered with the one sink. Cumulative temporality makes {@code processed} report
 * totals, which the tests compare before and after.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "cumulative")
class SpanProcessorMetricsForkedTest extends DDCoreJavaSpecification {
  private static final String QUEUE_SIZE = "otel.sdk.processor.span.queue.size";
  private static final String CAPACITY = "otel.sdk.processor.span.queue.capacity";
  private static final String PROCESSED = "otel.sdk.processor.span.processed";
  private static final String QUEUE_FULL = "queue_full";
  private static final String ALREADY_SHUTDOWN = "already_shutdown";
  private static final String SPANS = "{span}";

  private final HealthMetrics sink = otelSink();

  /**
   * The queue size is the spans held in the registered budgets, sampled-out ones included, until
   * the serializer consumes them. Unlimited budgets count nothing and register nothing, so the size
   * is not reported before a limited budget registers. Capacity is never reported: the budget is
   * not a maximum.
   */
  @Test
  void queueSizeCountsTheSpansHeldInTheBudgets() {
    sink.onSpanBudget(SpanBudget.unlimited());
    assertTrue(collect().points(QUEUE_SIZE).isEmpty(), "no limited budget registered");

    SpanBudget budget = SpanBudget.of(100);
    sink.onSpanBudget(budget);
    PayloadDispatcher dispatcher = mock(PayloadDispatcher.class);
    DDAgentWriter writer =
        writer(
            new TraceProcessingWorker(
                1024, budget, sink, dispatcher, () -> false, FAST_LANE, -1, MILLISECONDS, null),
            dispatcher);
    Map<String, Long> before = processed();
    try {
      // not started yet, so nothing drains the queues
      writer.write(trace(USER_KEEP, 2));
      writer.write(trace(SAMPLER_DROP, 3)); // secondary queue: held, but never processed
      OtelMetricCollector held = collect();
      assertQueueSize(held, 5);
      assertEquals(SPANS, held.descriptors.get(QUEUE_SIZE).getUnit().toString());
      DataPointEntry size = held.points(QUEUE_SIZE).get(0);
      assertEquals("datadog_trace_processor", size.attrs.get("otel.component.type"));
      assertEquals("datadog_trace_processor/0", size.attrs.get("otel.component.name"));
      assertTrue(held.points(CAPACITY).isEmpty(), CAPACITY + " is not reported");
      assertProcessed(before, 0, 0, 0);

      writer.start();
      new PollingConditions(10).eventually(() -> assertQueueSize(collect(), 0));
    } finally {
      writer.close();
    }
    assertProcessed(before, 2, 0, 0);
  }

  /**
   * A writer that closes with spans still queued never releases them, so closing unregisters its
   * budget: the queue size stops counting them, while other writers' budgets stay counted.
   */
  @Test
  void closingAWriterStopsCountingItsQueuedSpans() {
    SpanBudget other = SpanBudget.of(100);
    sink.onSpanBudget(other);
    assertTrue(other.tryAdmitKept(2));
    SpanBudget closing = SpanBudget.of(100);
    sink.onSpanBudget(closing);
    // never started, so nothing drains the queue and the final flush fails
    DDAgentWriter writer =
        writer(
            new TraceProcessingWorker(
                1024,
                closing,
                sink,
                mock(PayloadDispatcher.class),
                () -> false,
                FAST_LANE,
                -1,
                MILLISECONDS,
                null),
            null);
    try {
      writer.write(trace(USER_KEEP, 3));
      assertQueueSize(collect(), 5);

      writer.close();
      assertEquals(3, closing.used(), "the closed writer still holds its spans");
      assertQueueSize(collect(), 2);
    } finally {
      sink.onSpanBudgetClosed(other);
    }
    assertTrue(collect().points(QUEUE_SIZE).isEmpty(), "no budget left to report");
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
      new PollingConditions(10).eventually(() -> assertEquals(8, dispatched.get()));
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

  /**
   * LLM Observability's MultiWriter gives every trace to an intake writer and to the agent writer.
   * Only the agent writer reports the span processor, so each span is held, processed and dropped
   * once.
   */
  @Test
  void multiWriterReportsTheSpanProcessorOnce() {
    SpanBudget intakeBudget = SpanBudget.of(100);
    SpanBudget agentBudget = SpanBudget.of(100);
    sink.onSpanBudget(intakeBudget);
    sink.onSpanBudget(agentBudget);
    PayloadDispatcher intakeDispatcher = mock(PayloadDispatcher.class);
    PayloadDispatcher agentDispatcher = mock(PayloadDispatcher.class);
    MultiWriter writer =
        new MultiWriter(
            new Writer[] {
              new DDIntakeWriter(
                  new TraceProcessingWorker(
                      1024,
                      intakeBudget,
                      sink,
                      intakeDispatcher,
                      () -> false,
                      FAST_LANE,
                      -1,
                      MILLISECONDS,
                      null),
                  intakeDispatcher,
                  sink,
                  1,
                  SECONDS,
                  false),
              writer(
                  new TraceProcessingWorker(
                      1024,
                      agentBudget,
                      sink,
                      agentDispatcher,
                      () -> false,
                      FAST_LANE,
                      -1,
                      MILLISECONDS,
                      null),
                  agentDispatcher)
            });
    Map<String, Long> before = processed();

    // not started yet, so nothing drains the queues
    writer.write(trace(USER_KEEP, 2));
    assertEquals(2, intakeBudget.used(), "the intake writer holds its copy");
    assertQueueSize(collect(), 2);

    writer.start();
    new PollingConditions(10).eventually(() -> assertQueueSize(collect(), 0));
    writer.close();
    writer.write(trace(USER_KEEP, 3));

    assertProcessed(before, 2, 0, 3);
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
      writer.write(trace(USER_KEEP, 2));
      writer.flush();
    } finally {
      writer.close();
    }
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
    assertEquals(SPANS, metrics.descriptors.get(PROCESSED).getUnit().toString());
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

  private static void assertQueueSize(OtelMetricCollector metrics, long spans) {
    List<DataPointEntry> points = metrics.points(QUEUE_SIZE);
    assertEquals(1, points.size(), QUEUE_SIZE + " points");
    assertEquals(spans, points.get(0).value.longValue(), QUEUE_SIZE);
  }
}
