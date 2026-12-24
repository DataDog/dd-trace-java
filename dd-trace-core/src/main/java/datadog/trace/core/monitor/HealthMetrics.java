package datadog.trace.core.monitor;

import datadog.trace.common.writer.RemoteApi;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.core.DDSpan;
import datadog.trace.core.propagation.opg.OrgGuard;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Callback for monitoring the health of the DDAgentWriter. Provides hooks for major lifecycle
 * events...
 *
 * <ul>
 *   <li>start
 *   <li>shutdown
 *   <li>publishing to disruptor
 *   <li>serializing
 *   <li>sending to agent
 * </ul>
 */
public abstract class HealthMetrics implements AutoCloseable {
  public static HealthMetrics NO_OP = new HealthMetrics() {};

  public void start() {}

  public void onStart(final int queueCapacity) {}

  /**
   * A writer's span budget, registered when the writer is created; each writer that uses one has
   * its own. Unlimited budgets may be passed and are ignored.
   */
  public void onSpanBudget(final SpanBudget spanBudget) {}

  /**
   * Unregisters a writer's span budget, when the writer's span processor closes, or when a {@code
   * MultiWriter} stops the writer reporting the span processor because another of its writers
   * reports the same traces. Budgets that were never registered, or are unlimited, may be passed
   * and are ignored.
   */
  public void onSpanBudgetClosed(final SpanBudget spanBudget) {}

  public void onShutdown(final boolean flushSuccess) {}

  public void onPublish(final List<DDSpan> trace, final int samplingPriority) {}

  public void onFailedPublish(final int samplingPriority, final int spanCount) {}

  public void onPartialPublish(final int numberOfDroppedSpans) {}

  public void onScheduleFlush(final boolean previousIncomplete) {}

  public void onFlush(final boolean early) {}

  public void onPartialFlush(final int sizeInBytes) {}

  public void onSingleSpanSample() {}

  public void onSingleSpanUnsampled() {}

  public void onSerialize(final int serializedSizeInBytes) {}

  public void onFailedSerialize(final List<DDSpan> trace, final Throwable optionalCause) {}

  public void onCreateSpan(final DDSpan span) {}

  /**
   * Called once per span when it ends: on {@code finish()}, or on {@code phasedFinish()} before the
   * span is published.
   */
  public void onEndSpan() {}

  /** Called once per span when it is published to its trace, after it ends. */
  public void onFinishSpan() {}

  public void onCreateTrace() {}

  public void onScopeCloseError(boolean manual) {}

  public void onCaptureContinuation() {}

  public void onCancelContinuation() {}

  public void onFinishContinuation() {}

  public void onActivateScope() {}

  public void onCloseScope() {}

  public void onScopeStackOverflow() {}

  /**
   * Reports that the Org Propagation Guard dropped the inbound Datadog context for an extracted
   * trace.
   */
  public void onOrgGuardEnforce(OrgGuard.Reason reason) {}

  public void onSend(
      final int traceCount, final int sizeInBytes, final RemoteApi.Response response) {}

  public void onFailedSend(
      final int traceCount, final int sizeInBytes, final RemoteApi.Response response) {}

  /**
   * Whether this sink reports the export hooks below. When it doesn't, {@link
   * ExportRecorder#create} returns {@link ExportRecorder#NO_OP} so sends skip the timing work.
   */
  public boolean recordsExports() {
    return false;
  }

  /**
   * Reports that {@code exporter} started sending {@code itemCount} items. Called through {@link
   * ExportRecorder}, which pairs it with exactly one {@link #onExportEnd}.
   */
  public void onExportStart(final OtelExporterId exporter, final long itemCount) {}

  /**
   * Reports that {@code exporter} finished sending {@code itemCount} items after {@code
   * durationNanos}, retries included.
   *
   * @param response the sender's response, which may report a failure; null when the send threw
   * @param error the exception the send threw, or null
   */
  public void onExportEnd(
      final OtelExporterId exporter,
      final long itemCount,
      final long durationNanos,
      @Nullable final RemoteApi.Response response,
      @Nullable final Throwable error) {}

  /**
   * Reports that metric reader {@code reader} finished one collection after {@code durationNanos}.
   *
   * @param error the exception the collection threw, or null when it succeeded
   */
  public void onMetricCollection(
      final OtelComponentId reader, final long durationNanos, @Nullable final Throwable error) {}

  /**
   * Reports that the span processor finished with {@code spanCount} spans: taken off its queue for
   * the dispatcher when {@code dropReason} is null (counted even if serializing them then fails),
   * otherwise dropped for that reason. Sampling drops are not reported here; {@link
   * #onFailedPublish} still reports every drop.
   */
  public void onProcessorSpans(
      final int spanCount, @Nullable final ProcessorDropReason dropReason) {}

  /** Why the span processor dropped spans that it would otherwise have handed on. */
  public enum ProcessorDropReason {
    /** The primary queue was full. */
    QUEUE_FULL,
    /** The writer was already closed. */
    ALREADY_SHUTDOWN
  }

  public void onLongRunningUpdate(final int dropped, final int write, final int expired) {}

  /**
   * Report that a trace has been used to compute client stats.
   *
   * @param countedSpan the number of spans used for the stat computation
   * @param totalSpan the number of total spans in the trace
   * @param dropped true if the trace can be dropped. Note: the PayloadDispatcher also count this.
   *     However, this counter will report how many p0 dropped we could achieve before that the span
   *     got sampled.
   */
  public void onClientStatTraceComputed(
      final int countedSpan, final int totalSpan, boolean dropped) {}

  public void onClientStatPayloadSent() {}

  public void onClientStatErrorReceived() {}

  public void onClientStatDowngraded() {}

  /** A stats payload was larger than the writer's cap, so it was dropped instead of sent. */
  public void onClientStatPayloadDropped() {}

  public void onStatsAggregateDropped() {}

  /**
   * Reports a single span whose stats snapshot was dropped because the aggregator inbox was full.
   */
  public void onStatsInboxFull() {}

  /**
   * Reports a batch of {@code count} tag values collapsed into the {@code blocked_by_tracer}
   * sentinel for {@code tag} during the just-completed reporting cycle (per-tag cardinality budget
   * exhausted, or per-value length cap exceeded). Called from the aggregator thread once per
   * affected tag at cycle reset, so the implementation can do a single counter update rather than
   * one per blocked value.
   */
  public void onTagCardinalityBlocked(String[] statsDTag, long count) {}

  /**
   * @return Human-readable summary of the current health metrics.
   */
  public String summary() {
    return "";
  }

  @Override
  public void close() {}
}
