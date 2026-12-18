package datadog.trace.common.writer;

import static datadog.trace.util.AgentThreadFactory.AgentThread.TRACE_PROCESSOR;
import static datadog.trace.util.AgentThreadFactory.THREAD_JOIN_TIMOUT_MS;
import static datadog.trace.util.AgentThreadFactory.newAgentThread;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import datadog.common.container.ServerlessInfo;
import datadog.common.queue.MessagePassingBlockingQueue;
import datadog.common.queue.Queues;
import datadog.communication.ddagent.DroppingPolicy;
import datadog.trace.api.Config;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.instrumentation.api.SpanPostProcessor;
import datadog.trace.common.sampling.SingleSpanSampler;
import datadog.trace.common.writer.ddagent.FlushEvent;
import datadog.trace.common.writer.ddagent.Prioritization;
import datadog.trace.common.writer.ddagent.PrioritizationStrategy;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.core.CoreSpan;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.HealthMetrics;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.jctools.queues.MessagePassingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Worker which applies rules to traces and serializes the results. Upon completion, the serialized
 * traces are published in batches to the Datadog Agent}.
 *
 * <p>publishing to the buffer will not block the calling thread, but instead will return false if
 * the buffer is full. This is to avoid impacting an application thread.
 */
public class TraceProcessingWorker implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(TraceProcessingWorker.class);

  private final PrioritizationStrategy prioritizationStrategy;
  private final MessagePassingBlockingQueue<Object> primaryQueue;
  private final MessagePassingBlockingQueue<Object> secondaryQueue;
  private final HealthMetrics healthMetrics;

  private final TraceSerializingHandler serializingHandler;
  private final Thread serializerThread;
  private final int capacity;
  private final SpanBudget spanBudget;

  private final SpanSamplingWorker spanSamplingWorker;

  // In Lambda the environment can freeze as soon as a flush returns, so also flush the secondary
  // queue there rather than leaving sampled-out traces for a periodic flush that may never run.
  private final boolean flushSecondaryQueue =
      ServerlessInfo.get().isRunningInServerlessEnvironment();

  /** Uses the configured writer span budget. */
  public TraceProcessingWorker(
      final int capacity,
      final HealthMetrics healthMetrics,
      final PayloadDispatcher dispatcher,
      final DroppingPolicy droppingPolicy,
      final Prioritization prioritization,
      final long flushInterval,
      final TimeUnit timeUnit,
      final SingleSpanSampler singleSpanSampler) {
    this(
        capacity,
        prioritization.spanBudget(Config.get().getTraceWriterSpanBudget()),
        healthMetrics,
        dispatcher,
        droppingPolicy,
        prioritization,
        flushInterval,
        timeUnit,
        singleSpanSampler);
  }

  /**
   * @param spanBudget the span budget the queues count traces against, possibly shared with other
   *     workers and with health metrics; a prioritization that doesn't use one gets an unlimited
   *     budget instead
   */
  public TraceProcessingWorker(
      final int capacity,
      final SpanBudget spanBudget,
      final HealthMetrics healthMetrics,
      final PayloadDispatcher dispatcher,
      final DroppingPolicy droppingPolicy,
      final Prioritization prioritization,
      final long flushInterval,
      final TimeUnit timeUnit,
      final SingleSpanSampler singleSpanSampler) {
    this.capacity = capacity;
    this.spanBudget = prioritization.usesSpanBudget() ? spanBudget : SpanBudget.unlimited();
    this.primaryQueue = createQueue(capacity);
    this.secondaryQueue = createQueue(capacity);
    this.healthMetrics = healthMetrics;
    this.spanSamplingWorker =
        SpanSamplingWorker.build(
            capacity,
            primaryQueue,
            secondaryQueue,
            singleSpanSampler,
            healthMetrics,
            this.spanBudget,
            droppingPolicy);
    this.prioritizationStrategy =
        prioritization.create(
            primaryQueue,
            secondaryQueue,
            spanSamplingWorker.getSpanSamplingQueue(),
            this.spanBudget,
            droppingPolicy);

    this.serializingHandler =
        new TraceSerializingHandler(
            primaryQueue,
            secondaryQueue,
            healthMetrics,
            dispatcher,
            flushInterval,
            timeUnit,
            this.spanBudget);
    this.serializerThread = newAgentThread(TRACE_PROCESSOR, serializingHandler);
  }

  public void start() {
    this.serializerThread.start();
    this.spanSamplingWorker.start();
  }

  public boolean flush(long timeout, TimeUnit timeUnit) {
    long deadline = System.nanoTime() + timeUnit.toNanos(timeout);
    CountDownLatch latch = new CountDownLatch(flushSecondaryQueue ? 2 : 1);
    FlushEvent flush = new FlushEvent(latch);
    try {
      return offer(primaryQueue, flush, deadline)
          && (!flushSecondaryQueue || offer(secondaryQueue, flush, deadline))
          && latch.await(deadline - System.nanoTime(), NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private boolean offer(MessagePassingBlockingQueue<Object> queue, FlushEvent flush, long deadline)
      throws InterruptedException {
    // offer before checking the serializer: it may not have started yet (e.g. on IBM JDK 8)
    while (!queue.offer(flush)) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0 || !serializerThread.isAlive()) {
        return false;
      }
      NANOSECONDS.sleep(Math.min(remaining, MILLISECONDS.toNanos(1)));
    }
    return true;
  }

  @Override
  public void close() {
    spanSamplingWorker.close();
    serializerThread.interrupt();
    try {
      serializerThread.join(THREAD_JOIN_TIMOUT_MS);
    } catch (InterruptedException ignored) {
    }
    // spans still queued are never released, so stop reporting them
    healthMetrics.onSpanBudgetClosed(spanBudget);
  }

  /**
   * Stops reporting this worker's spans to the span processor metrics, {@code processed} and {@code
   * queue.size}, for a {@link MultiWriter} writer whose traces another writer reports. Call before
   * the worker starts.
   */
  void stopCountingProcessorSpans() {
    serializingHandler.countsProcessorSpans = false;
    spanSamplingWorker.stopCountingProcessorSpans();
    healthMetrics.onSpanBudgetClosed(spanBudget);
  }

  public <T extends CoreSpan<T>> PrioritizationStrategy.PublishResult publish(
      T root, int samplingPriority, final List<T> trace) {
    return prioritizationStrategy.publish(root, samplingPriority, trace);
  }

  @VisibleForTesting
  SpanBudget spanBudget() {
    return spanBudget;
  }

  public int getCapacity() {
    return capacity;
  }

  public long getRemainingCapacity() {
    // only advertise primary capacity (partly to keep test which aims to saturate the queue happy)
    return primaryQueue.remainingCapacity();
  }

  @VisibleForTesting
  MessagePassingBlockingQueue<Object> getPrimaryQueue() {
    return primaryQueue;
  }

  @VisibleForTesting
  MessagePassingBlockingQueue<Object> getSecondaryQueue() {
    return secondaryQueue;
  }

  private static MessagePassingBlockingQueue<Object> createQueue(int capacity) {
    return Queues.mpscBlockingConsumerArrayQueue(capacity);
  }

  public static class TraceSerializingHandler implements Runnable {

    private final MessagePassingBlockingQueue<Object> primaryQueue;
    private final MessagePassingBlockingQueue<Object> secondaryQueue;
    private final HealthMetrics healthMetrics;
    private final long ticksRequiredToFlush;
    private final boolean doTimeFlush;
    private final PayloadDispatcher payloadDispatcher;
    private final SpanBudget spanBudget;
    // set before the serializer thread starts, which publishes it to that thread
    private boolean countsProcessorSpans = true;
    private long lastTicks;

    public TraceSerializingHandler(
        final MessagePassingBlockingQueue<Object> primaryQueue,
        final MessagePassingBlockingQueue<Object> secondaryQueue,
        final HealthMetrics healthMetrics,
        final PayloadDispatcher payloadDispatcher,
        final long flushInterval,
        final TimeUnit timeUnit,
        final SpanBudget spanBudget) {
      this.spanBudget = spanBudget;
      this.primaryQueue = primaryQueue;
      this.secondaryQueue = secondaryQueue;
      this.healthMetrics = healthMetrics;
      this.doTimeFlush = flushInterval > 0;
      this.payloadDispatcher = payloadDispatcher;
      if (doTimeFlush) {
        this.lastTicks = System.nanoTime();
        this.ticksRequiredToFlush = timeUnit.toNanos(flushInterval);
      } else {
        this.ticksRequiredToFlush = Long.MAX_VALUE;
      }
    }

    @Override
    public void run() {
      try {
        runDutyCycle();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      log.debug(
          "Datadog trace processor exited. Publishing traces stopped. Unpublished traces left: {}",
          !queuesAreEmpty());
    }

    private void runDutyCycle() throws InterruptedException {
      Thread thread = Thread.currentThread();
      while (!thread.isInterrupted()) {
        consumeFromPrimaryQueue();
        consumeFromSecondaryQueue();
        flushIfNecessary();
      }
    }

    @SuppressWarnings("unchecked")
    public void onEvent(Object event) {
      // publish an incomplete batch if
      // 1. we get a heartbeat, and it's time to send (early heartbeats will be ignored)
      // 2. a synchronous flush command is received (at shutdown)
      try {
        if (event instanceof List) {
          List<DDSpan> trace = (List<DDSpan>) event;
          try {
            maybeTracePostProcessing(trace);
            // TODO populate `_sample_rate` metric in a way that accounts for lost/dropped traces
            payloadDispatcher.addTrace(trace);
          } finally {
            // serialized or failed, the writer no longer holds these spans
            spanBudget.release(trace.size());
          }
        } else if (event instanceof FlushEvent) {
          // The flush marker only goes to the primary queue, so drain the secondary queue too:
          // sampled-out traces can carry LLM Observability spans that must still be sent.
          consumeFromSecondaryQueue();
          payloadDispatcher.flush();
          ((FlushEvent) event).sync();
        }
      } catch (final Throwable e) {
        if (log.isDebugEnabled()) {
          log.debug("Error while serializing trace", e);
        }
        List<DDSpan> data = event instanceof List ? (List<DDSpan>) event : null;
        healthMetrics.onFailedSerialize(data, e);
      }
    }

    /**
     * Counts a primary-queue trace as processed by the span processor, then handles it. Secondary
     * queue traces are not counted: they are sampled out and kept only for client-side stats.
     * Nothing is counted for a {@link MultiWriter} writer that doesn't report the span processor.
     */
    @SuppressWarnings("unchecked")
    private void onPrimaryEvent(Object event) {
      if (countsProcessorSpans && event instanceof List) {
        healthMetrics.onProcessorSpans(((List<DDSpan>) event).size(), null);
      }
      onEvent(event);
    }

    protected void consumeFromPrimaryQueue() throws InterruptedException {
      Object event = primaryQueue.poll(100, MILLISECONDS);
      if (null != event) {
        // there's a high priority trace, consume it,
        // and then drain whatever's in the queue
        onPrimaryEvent(event);
        primaryQueue.drain(this::onPrimaryEvent, primaryQueue.size());
      }
    }

    protected void consumeFromSecondaryQueue() {
      // if there's something there now, take it and try to fill a batch,
      // if not, it's the secondary queue so get back to polling the primary ASAP
      Object event = secondaryQueue.poll();
      if (null != event) {
        onEvent(event);
        consumeBatch(secondaryQueue);
      }
    }

    protected void flushIfNecessary() {
      if (shouldFlush()) {
        payloadDispatcher.flush();
      }
    }

    private boolean shouldFlush() {
      if (doTimeFlush) {
        long nanoTime = System.nanoTime();
        long ticks = nanoTime - lastTicks;
        if (ticks > ticksRequiredToFlush) {
          lastTicks = nanoTime;
          return true;
        }
      }
      return false;
    }

    private void consumeBatch(MessagePassingQueue<Object> queue) {
      queue.drain(this::onEvent, queue.size());
    }

    protected boolean queuesAreEmpty() {
      return primaryQueue.isEmpty() && secondaryQueue.isEmpty();
    }

    private void maybeTracePostProcessing(List<DDSpan> trace) {
      if (trace == null || trace.isEmpty()) {
        return;
      }

      final SpanPostProcessor postProcessor = SpanPostProcessor.Holder.INSTANCE;
      try {
        final long timeout = Config.get().getTracePostProcessingTimeout();
        final long deadline = System.nanoTime() + timeout * 1000 * 1000;
        final boolean[] timedOut = {false};
        final BooleanSupplier timeoutCheck =
            () -> {
              if (timedOut[0]) {
                return true;
              }
              if (System.nanoTime() > deadline) {
                timedOut[0] = true;
              }
              return timedOut[0];
            };
        for (DDSpan span : trace) {
          postProcessor.process(span, timeoutCheck);
        }
      } catch (Throwable e) {
        log.debug("Error while trace post-processing", e);
      }
    }
  }
}
