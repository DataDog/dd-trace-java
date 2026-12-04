package datadog.trace.bootstrap.instrumentation.api;

/**
 * The JVM-wide token bucket that pays for the extra event slots a running CPA trace draws once its
 * own budget is spent. It holds one second of {@code ratePerSecond} (at least one chunk), so over
 * any window the traces together draw at most that rate plus one second's worth.
 */
final class ExtraBudget {
  private static final long NANOS_PER_SECOND = 1_000_000_000L;

  private final long ratePerSecond;
  private final long capacity;
  private long tokens;
  private long lastRefillNanos;

  ExtraBudget(int ratePerSecond, int chunk, long nowNanos) {
    this.ratePerSecond = ratePerSecond;
    this.capacity = Math.max(ratePerSecond, chunk);
    this.tokens = capacity;
    this.lastRefillNanos = nowNanos;
  }

  /**
   * Takes {@code slots} tokens, all or none. Draws are rare (one per chunk of events), so the
   * bucket is a plain monitor.
   */
  synchronized boolean take(int slots, long nowNanos) {
    refill(nowNanos);
    if (tokens < slots) {
      return false;
    }
    tokens -= slots;
    return true;
  }

  /**
   * Adds the tokens earned since the last refill. The clock advances only by the time those tokens
   * took, so a rate below one token per call is not lost to rounding; a full bucket restarts it.
   * Elapsed time is clamped to the time a full refill takes, which keeps the product in range.
   */
  private void refill(long nowNanos) {
    long elapsed = nowNanos - lastRefillNanos;
    if (elapsed <= 0) {
      return;
    }
    long fullRefillNanos = capacity * NANOS_PER_SECOND / ratePerSecond;
    long earned = Math.min(elapsed, fullRefillNanos) * ratePerSecond / NANOS_PER_SECOND;
    if (earned == 0) {
      return;
    }
    tokens = Math.min(capacity, tokens + earned);
    lastRefillNanos =
        tokens == capacity || elapsed >= fullRefillNanos
            ? nowNanos
            : lastRefillNanos + earned * NANOS_PER_SECOND / ratePerSecond;
  }
}
