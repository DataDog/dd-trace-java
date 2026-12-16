package datadog.trace.core.traceinterceptor;

import datadog.trace.api.DDTags;
import datadog.trace.api.interceptor.AbstractTraceInterceptor;
import datadog.trace.api.interceptor.MutableSpan;
import java.util.Collection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This trace latency interceptor is disabled by default. We can activate it by setting the value of
 * dd.trace.latency.interceptor.value to a positive value This value should be in milliseconds and
 * this interceptor will retain any local trace who has a root span duration greater than this
 * value. The activation of this interceptor is ignored if partial flush is enabled in order to
 * avoid incomplete local trace (incomplete chunk of trace). Note that since we're changing the
 * sampling priority at the end of local trace, there is no guarantee to get complete traces, since
 * the original sampling priority for this trace may have already been propagated.
 */
public class LatencyTraceInterceptor extends AbstractTraceInterceptor {
  private static final Logger log = LoggerFactory.getLogger(LatencyTraceInterceptor.class);

  private final long latencyNanos;

  /**
   * Creates an interceptor that keeps the local traces longer than a threshold.
   *
   * @param thresholdMillis the threshold, in milliseconds
   */
  public LatencyTraceInterceptor(int thresholdMillis) {
    super(Priority.ROOT_SPAN_LATENCY);
    this.latencyNanos = thresholdMillis * 1000000L;
  }

  @Override
  public Collection<? extends MutableSpan> onTraceComplete(
      Collection<? extends MutableSpan> latencyTrace) {
    if (latencyTrace.isEmpty()) {
      return latencyTrace;
    }
    MutableSpan rootSpan = latencyTrace.iterator().next().getLocalRootSpan();
    if (rootSpan != null && rootSpan.getDurationNano() > this.latencyNanos) {
      rootSpan.setTag(DDTags.MANUAL_KEEP, true);
    }
    return latencyTrace;
  }
}
