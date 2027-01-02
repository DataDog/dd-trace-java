package datadog.trace.common.writer;

import static datadog.trace.api.sampling.PrioritySampling.SAMPLER_DROP;
import static datadog.trace.api.sampling.PrioritySampling.UNSET;
import static datadog.trace.api.sampling.PrioritySampling.USER_DROP;
import static java.util.concurrent.TimeUnit.MINUTES;

import datadog.logging.RatelimitedLogger;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.monitor.HealthMetrics.ProcessorDropReason;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This writer buffers traces and sends them to the provided DDApi instance. Buffering is done with
 * a disruptor to limit blocking the application threads. Internally, the trace is serialized and
 * put onto a separate disruptor that does block to decouple the CPU intensive from the IO bound
 * threads.
 *
 * <p>[Application] -> [trace processing buffer] -> [serialized trace batching buffer] -> [dd-agent]
 *
 * <p>Note: the first buffer is non-blocking and will discard if full, the second is blocking and
 * will cause back pressure on the trace processing (serializing) thread.
 *
 * <p>If the buffer is filled traces are discarded before serializing. Once serialized every effort
 * is made to keep, to avoid wasting the serialization effort.
 */
public abstract class RemoteWriter implements Writer {

  private static final Logger log = LoggerFactory.getLogger(RemoteWriter.class);

  private final RatelimitedLogger rlLog = new RatelimitedLogger(log, 1, MINUTES);

  protected final TraceProcessingWorker traceProcessingWorker;
  private final PayloadDispatcher dispatcher;
  private final boolean alwaysFlush;
  private final int flushTimeout;
  private final TimeUnit flushTimeoutUnit;

  private volatile boolean closed;
  // cleared by a MultiWriter whose other writer reports the span processor
  private volatile boolean countsProcessorSpans = true;
  public final HealthMetrics healthMetrics;

  protected RemoteWriter(
      final TraceProcessingWorker traceProcessingWorker,
      final PayloadDispatcher dispatcher,
      final HealthMetrics healthMetrics,
      final int flushTimeout,
      final TimeUnit flushTimeoutUnit,
      final boolean alwaysFlush) {
    this.traceProcessingWorker = traceProcessingWorker;
    this.dispatcher = dispatcher;
    this.healthMetrics = healthMetrics;
    this.flushTimeout = flushTimeout;
    this.flushTimeoutUnit = flushTimeoutUnit;
    this.alwaysFlush = alwaysFlush;
  }

  protected RemoteWriter(
      final TraceProcessingWorker traceProcessingWorker,
      final PayloadDispatcher dispatcher,
      final HealthMetrics healthMetrics,
      final boolean alwaysFlush) {
    // Default constructor with 1 second of flush timeout. Used by the DDAgentWriter.
    this(traceProcessingWorker, dispatcher, healthMetrics, 1, TimeUnit.SECONDS, alwaysFlush);
  }

  @Override
  public void write(final List<DDSpan> trace) {
    if (closed) {
      // We can't add events after shutdown otherwise it will never complete shutting down.
      log.debug("Dropped due to shutdown: {}", trace);
      handleDroppedTrace(trace);
      if (primaryBound(trace)) {
        onProcessorDrop(trace.size(), ProcessorDropReason.ALREADY_SHUTDOWN);
      }
    } else {
      if (trace.isEmpty()) {
        log.debug("Dropped an empty trace.");
        handleDroppedTrace(trace);
      } else {
        final DDSpan root = trace.get(0);
        final int samplingPriority = root.samplingPriority();
        switch (traceProcessingWorker.publish(root, samplingPriority, trace)) {
          case ENQUEUED_FOR_SERIALIZATION:
            log.debug("Enqueued for serialization: {}", trace);
            healthMetrics.onPublish(trace, samplingPriority);
            break;
          case ENQUEUED_FOR_SINGLE_SPAN_SAMPLING:
            log.debug("Enqueued for single span sampling: {}", trace);
            break;
          case DROPPED_BY_POLICY:
            log.debug("Dropped by the policy: {}", trace);
            handleDroppedTrace(trace);
            break;
          case DROPPED_BUFFER_OVERFLOW:
            if (log.isDebugEnabled()) {
              log.debug("Dropped due to a buffer overflow: {}", trace);
            } else {
              rlLog.warn(
                  "Dropped a kept trace due to a buffer overflow: [{} spans]."
                      + " Traces are being produced faster than they can be sent to the agent.",
                  trace.size());
            }
            handleDroppedTrace(trace);
            onProcessorDrop(trace.size(), ProcessorDropReason.QUEUE_FULL);
            break;
          case DROPPED_BUFFER_OVERFLOW_SAMPLED_OUT:
            // Only sampled-out traces were lost, so this is not worth alarming the user over.
            log.debug("Dropped a sampled-out trace due to a buffer overflow: {}", trace);
            handleDroppedTrace(trace);
            break;
          case DROPPED_BUFFER_OVERFLOW_SINGLE_SPAN:
            if (log.isDebugEnabled()) {
              log.debug(
                  "Dropped a single span sampling candidate due to a buffer overflow: {}", trace);
            } else {
              rlLog.warn(
                  "Dropped a single span sampling candidate due to a buffer overflow: [{} spans]."
                      + " Traces are being produced faster than they can be sent to the agent.",
                  trace.size());
            }
            handleDroppedTrace(trace);
            break;
          case DROPPED_SPAN_BUDGET:
            if (log.isDebugEnabled()) {
              log.debug("Dropped a kept trace over the writer's span budget: {}", trace);
            } else {
              rlLog.warn(
                  "Dropped a kept trace over the writer's span budget: [{} spans]."
                      + " The writer is holding too many spans that haven't been sent yet.",
                  trace.size());
            }
            handleDroppedTrace(trace);
            // the budget bounds the processor's queue in spans, so to the span processor's
            // metrics this is a full queue
            onProcessorDrop(trace.size(), ProcessorDropReason.QUEUE_FULL);
            break;
          case DROPPED_SPAN_BUDGET_SAMPLED_OUT:
            // Only sampled-out traces were lost, so this is not worth alarming the user over.
            log.debug("Dropped a sampled-out trace over the writer's span budget: {}", trace);
            handleDroppedTrace(trace);
            break;
          case DROPPED_SPAN_BUDGET_SINGLE_SPAN:
            if (log.isDebugEnabled()) {
              log.debug(
                  "Dropped a single span sampling candidate over the writer's span budget: {}",
                  trace);
            } else {
              rlLog.warn(
                  "Dropped a single span sampling candidate over the writer's span budget:"
                      + " [{} spans]. The writer is holding too many spans that haven't been sent"
                      + " yet.",
                  trace.size());
            }
            handleDroppedTrace(trace);
            break;
        }
      }
    }
    if (alwaysFlush) {
      flush();
    }
  }

  /**
   * Stops reporting this writer's spans to the span processor metrics, for a {@link MultiWriter}
   * writer whose traces another writer reports. Call before the writer starts or is shared.
   */
  void stopCountingProcessorSpans() {
    countsProcessorSpans = false;
    traceProcessingWorker.stopCountingProcessorSpans();
  }

  private void onProcessorDrop(final int spanCount, final ProcessorDropReason dropReason) {
    if (countsProcessorSpans) {
      healthMetrics.onProcessorSpans(spanCount, dropReason);
    }
  }

  private void handleDroppedTrace(final List<DDSpan> trace) {
    int samplingPriority = trace.isEmpty() ? UNSET : trace.get(0).samplingPriority();
    healthMetrics.onFailedPublish(samplingPriority, trace.size());
    incrementDropCounts(trace.size());
  }

  /**
   * Whether an open writer would have put the trace on the primary queue, as {@code Prioritization}
   * does: force-kept, or not sampled out. Sampled-out traces are sampling drops, which the span
   * processor never sees.
   */
  private static boolean primaryBound(final List<DDSpan> trace) {
    if (trace.isEmpty()) {
      return false;
    }
    DDSpan root = trace.get(0);
    int samplingPriority = root.samplingPriority();
    return root.isForceKeep()
        || (samplingPriority != SAMPLER_DROP && samplingPriority != USER_DROP);
  }

  // Exposing some statistics for consumption by monitors
  public final long getCapacity() {
    return traceProcessingWorker.getCapacity();
  }

  @Override
  public boolean flush() {
    if (!closed) {
      if (traceProcessingWorker.flush(flushTimeout, flushTimeoutUnit)) {
        healthMetrics.onFlush(false);
        return true;
      }
    }
    return false;
  }

  @Override
  public void start() {
    if (!closed) {
      traceProcessingWorker.start();
      healthMetrics.start();
      healthMetrics.onStart((int) getCapacity());
    }
  }

  @Override
  public void close() {
    final boolean flushed = flush();
    closed = true;
    traceProcessingWorker.close();
    healthMetrics.onShutdown(flushed);
    healthMetrics.close();
  }

  @Override
  public void incrementDropCounts(int spanCount) {
    dispatcher.onDroppedTrace(spanCount);
  }

  // used by tests
  public Collection<RemoteApi> getApis() {
    return dispatcher.getApis();
  }
}
