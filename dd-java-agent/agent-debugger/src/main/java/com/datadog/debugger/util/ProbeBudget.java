package com.datadog.debugger.util;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-probe event budget
 *
 * <p>Evaluation order for a probe hit: condition, sampling, <b>budget</b>, send. {@link
 * #tryAcquire()} is the atomic "consume one unit" step; {@link #hasCapacity()} is a cheap,
 * non-consuming pre-check that lets callers skip condition evaluation and capture once the budget
 * is gone.
 *
 * <h2>Guarantee</h2>
 *
 * For {@link Unit#HOUR} and {@link Unit#DAY} the number of events admitted in <i>any</i> rolling
 * window of that length never exceeds {@code limit}. The budget may under-use the limit by at most
 * {@link #toleranceEvents()} events ({@code k - 1}, see below). When {@code limit < maxSlots} the
 * tolerance is 0 and the count is exact.
 *
 * <h2>Algorithm: count-quantized checkpoints</h2>
 *
 * Instead of one timestamp per event (O(limit) memory), only the timestamp of every {@code k}-th
 * admitted event (a <i>checkpoint</i>) is stored in a ring of fixed capacity, with {@code k =
 * ceil(limit / (maxSlots - 1))}.
 *
 * <ul>
 *   <li>{@code emitted}: number of events admitted so far.
 *   <li>{@code expired}: number of checkpoints known to be outside the window. When checkpoint
 *       number m has left the window, so have all {@code k*m} events up to it.
 *   <li>{@code C = emitted - k * expired} is therefore an upper bound of the true window count N,
 *       with {@code C - N <= k - 1}.
 *   <li>An event is admitted iff {@code C < limit}, hence {@code N <= C <= limit} always.
 * </ul>
 *
 * Memory is {@code ~4 * min(limit, maxSlots)} bytes, independent of traffic, allocated lazily in
 * 64-entry chunks.
 *
 * <h2>Clock</h2>
 *
 * Must be monotonic, in milliseconds (default: {@link System#nanoTime()}). Ring timestamps are
 * 32-bit and compared with wrap-around-safe subtraction, which is valid because a window is at most
 * 24h (far below 2^31 ms). If the probe was not touched for a whole window, all state is reset
 * instead (this also covers idle periods longer than the 32-bit range).
 *
 * <h2>Threading</h2>
 *
 * Thread-safe. Windowed budgets use a short {@code synchronized} section (only reached after
 * condition + sampling passed). Once exhausted, denials are served lock-free until the earliest
 * moment capacity can return.
 */
public abstract class ProbeBudget {
  private static final Logger LOGGER = LoggerFactory.getLogger(ProbeBudget.class);
  public static final long DEFAULT_LIMIT = 10_000L;
  public static final Unit DEFAULT_UNIT = Unit.HOUR;
  /**
   * Default ring capacity: 1024 * 4 B = 4 KB max per probe, tolerance below 0.1% of limit.
   */
  public static final int DEFAULT_MAX_SLOTS = 1024;
  /**
   * A status flip (BUDGET_EXCEEDED / EMITTING) is reported at most once per this interval.
   */
  public static final long DEFAULT_MIN_REPORT_INTERVAL_MS = 60_000L;

  public enum Unit {
    HOUR(3_600_000L),
    DAY(86_400_000L),
    TOTAL(0L);
    final long windowMs;

    Unit(long windowMs) {
      this.windowMs = windowMs;
    }

    public long windowMillis() {
      return windowMs;
    }
  }

  /**
   * Receives status transitions. Windowed budgets call it while holding their lock, so that
   * transitions are delivered in the order they were decided (a TOTAL budget reports a single
   * transition): implementations must be quick and must not call back into the budget. Exceptions
   * are swallowed.
   */
  public interface Listener {
    /**
     * The budget was exhausted: the probe now drops events (diagnostic status BUDGET_EXCEEDED).
     */
    void onBudgetExceeded(ProbeBudget budget);

    /**
     * Capacity returned and events are admitted again (diagnostic status EMITTING).
     */
    void onEmitting(ProbeBudget budget);
  }

  private static final Listener NO_LISTENER = new Listener() {
    @Override
    public void onBudgetExceeded(ProbeBudget budget) {}

    @Override
    public void onEmitting(ProbeBudget budget) {}
  };
  protected final long limit;
  protected final Unit unit;
  protected final Listener listener;

  private ProbeBudget(long limit, Unit unit, Listener listener) {
    this.limit = limit;
    this.unit = unit;
    this.listener = listener == null ? NO_LISTENER : listener;
  }

  /**
   * Default budget: 10,000 events per rolling hour.
   */
  public static ProbeBudget defaultBudget(Listener listener) {
    return create(DEFAULT_LIMIT, DEFAULT_UNIT, listener);
  }

  /**
   * Builds a budget from the (optional) attributes of the probe definition's {@code budget} object.
   * Each attribute falls back to its default independently.
   *
   * @throws IllegalArgumentException if {@code limit <= 0} or {@code unit} is unknown; the caller
   *     should then report an error diagnostic and not install the probe.
   */
  public static ProbeBudget fromDefinition(Long limit, String unit, Listener listener) {
    long l = limit == null ? DEFAULT_LIMIT : limit;
    Unit u = DEFAULT_UNIT;
    if (unit != null) {
      try {
        u = Unit.valueOf(unit.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "budget.unit must be one of HOUR, DAY, TOTAL but was '" + unit + "'"
        );
      }
    }
    return create(l, u, listener);
  }

  public static ProbeBudget create(long limit, Unit unit, Listener listener) {
    return create(
        limit,
        unit,
        listener,
        () -> System.nanoTime() / 1_000_000L,
        DEFAULT_MAX_SLOTS,
        DEFAULT_MIN_REPORT_INTERVAL_MS
    );
  }

  /**
   * Full factory (clock and sizing are injectable for tests).
   */
  public static ProbeBudget create(
      long limit,
      Unit unit,
      Listener listener,
      LongSupplier monotonicClockMs,
      int maxSlots,
      long minReportIntervalMs
  ) {
    if (limit <= 0) {
      throw new IllegalArgumentException("budget.limit must be an integer > 0 but was " + limit);
    }
    if (unit == null) {
      throw new IllegalArgumentException("budget.unit must not be null");
    }
    if (unit == Unit.TOTAL) {
      return new Total(limit, listener);
    }
    if (maxSlots < 2) {
      throw new IllegalArgumentException("maxSlots must be >= 2");
    }
    return new Windowed(limit, unit, listener, monotonicClockMs, maxSlots, minReportIntervalMs);
  }

  /**
   * Atomically consumes one unit of budget.
   *
   * @return true if the event may be sent, false if it must be dropped
   */
  public abstract boolean tryAcquire();

  /**
   * Cheap, lock-free, non-consuming check. {@code false} means the budget is certainly exhausted
   * right now. {@code true} is only a hint: the decision that counts is {@link #tryAcquire()}.
   */
  public abstract boolean hasCapacity();

  /**
   * Upper bound of the number of events currently counted in the window (or total so far).
   */
  public abstract long usedUpperBound();

  /**
   * Maximum number of events by which the budget may under-use the limit (0 means exact).
   */
  public abstract long toleranceEvents();

  /**
   * Re-evaluates the status without consuming budget and reports a due transition. Status flips are
   * otherwise only reported by {@link #tryAcquire()}, so without traffic a recovered budget would
   * never report EMITTING: callers holding an exhausted budget poll this periodically.
   */
  public void refreshStatus() {}

  public long limit() {
    return limit;
  }

  public Unit unit() {
    return unit;
  }

  @Override
  public String toString() {
    return "ProbeBudget{limit=" + limit + ", unit=" + unit + "}";
  }

  void fire(int event) {
    if (event == StatusReporter.NONE) {
      return;
    }
    try {
      if (event == StatusReporter.EXCEEDED) {
        listener.onBudgetExceeded(this);
      } else {
        listener.onEmitting(this);
      }
    } catch (Exception ex) {
      LOGGER.debug("Exception firing probe budget event {}", event, ex);
      // never let diagnostics break the application's hot path
    }
  }

  /**
   * Turns raw allow/deny outcomes into BUDGET_EXCEEDED / EMITTING transitions. With a sliding
   * window a hot probe frees and re-spends one slot at a time, so naive reporting would flip on
   * almost every hit. A flip is reported at most once per {@code minIntervalMs}; a throttled flip
   * stays pending and is reported by a later hit once the interval elapsed. Guarded by the owner's
   * monitor.
   */
  private static class StatusReporter {
    static final int NONE = 0;
    static final int EXCEEDED = 1;
    static final int EMITTING = 2;
    private final long minIntervalMs;
    private volatile boolean reportedExceeded;
    private boolean hasReported;
    private long lastReportMs;
    /**
     * Clock value from which a throttled flip can be reported, or {@link Long#MAX_VALUE} when no
     * flip is pending. Read lock-free by the fast paths so they let a due report through.
     */
    private volatile long pendingDueMs = Long.MAX_VALUE;

    StatusReporter(long minIntervalMs) {
      this.minIntervalMs = minIntervalMs;
    }

    int update(boolean exceeded, long nowMs) {
      if (exceeded == reportedExceeded) {
        pendingDueMs = Long.MAX_VALUE;
        return NONE;
      }
      if (hasReported && nowMs - lastReportMs < minIntervalMs) {
        pendingDueMs = lastReportMs + minIntervalMs;
        return NONE;
      }
      reportedExceeded = exceeded;
      hasReported = true;
      lastReportMs = nowMs;
      pendingDueMs = Long.MAX_VALUE;
      return exceeded ? EXCEEDED : EMITTING;
    }

    /**
     * Like {@link #update} but for a status poll, which is not a hit: a poll may report a recovery
     * or deliver a throttled exhaustion, but never reports an exhaustion on its own (a budget used
     * up to its limit without any dropped event is not exceeded).
     */
    int refresh(boolean exceeded, long nowMs) {
      if (exceeded && !reportedExceeded && pendingDueMs == Long.MAX_VALUE) {
        return NONE;
      }
      return update(exceeded, nowMs);
    }

    /**
     * True when a throttled flip is pending and its report interval has elapsed.
     */
    boolean isReportDue(long nowMs) {
      return nowMs >= pendingDueMs;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // TOTAL: a plain capped counter, no window
  // ---------------------------------------------------------------------------------------------
  private static class Total extends ProbeBudget {
    private final AtomicLong used = new AtomicLong();
    private final AtomicBoolean reported = new AtomicBoolean();
    private volatile boolean exhausted;

    Total(long limit, Listener listener) {
      super(limit, Unit.TOTAL, listener);
    }

    @Override
    public boolean tryAcquire() {
      if (exhausted) {
        return false;
      }
      while (true) {
        long c = used.get();
        if (c >= limit) {
          exhausted = true;
          if (reported.compareAndSet(false, true)) {
            fire(StatusReporter.EXCEEDED);
          }
          return false;
        }
        if (used.compareAndSet(c, c + 1)) {
          return true;
        }
      }
    }

    @Override
    public boolean hasCapacity() {
      // only flipped by a denial in tryAcquire, so that the denial reporting BUDGET_EXCEEDED is
      // never short-circuited by callers checking hasCapacity first
      return !exhausted;
    }

    @Override
    public long usedUpperBound() {
      return Math.min(used.get(), limit);
    }

    @Override
    public long toleranceEvents() {
      return 0;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // HOUR / DAY: rolling window with count-quantized checkpoints
  // ---------------------------------------------------------------------------------------------
  private static class Windowed extends ProbeBudget {
    private static final int CHUNK = 64;
    private final LongSupplier clock;
    /**
     * Window length, kept as an int to match the 32-bit checkpoint timestamps: the wrap-safe age
     * computation requires the window to stay below 2^31 ms (~24.8 days).
     */
    private final int windowMs;
    /**
     * Checkpoint stride: one timestamp stored every k admitted events.
     */
    private final long k;
    /**
     * Ring capacity in checkpoints (multiple of CHUNK, always >= limit / k + 1).
     */
    private final int slots;
    /**
     * Checkpoint timestamps, lazily allocated, indexed by slot / CHUNK. Stored as truncated 32-bit
     * ints rather than longs to halve memory (4 KB instead of 8 KB per probe at the default ring
     * size); ages are computed with wrap-safe int subtraction, valid while the window stays below
     * 2^31 ms (see windowMs).
     */
    private final int[][] chunks;
    private final StatusReporter reporter;
    private final Object lock = new Object();
    // Guarded by "lock":
    // events admitted since the last reset
    private long emitted;
    // checkpoints known to be outside the window
    private long expired;
    // 64-bit clock value at the previous locked call
    private long lastSeenMs;
    private boolean seen;
    // Lock-free fast path for "still exhausted":
    private volatile boolean exhausted;
    // earliest clock value at which capacity can come back
    private volatile long retryAtMs;

    Windowed(
        long limit,
        Unit unit,
        Listener listener,
        LongSupplier clock,
        int maxSlots,
        long minReportIntervalMs
    ) {
      super(limit, unit, listener);
      this.clock = clock;
      this.windowMs = (int) unit.windowMs;
      // ceil(limit / (maxSlots - 1)) without overflow for limits close to Long.MAX_VALUE.
      // Exact (k == 1) whenever the ring can hold one checkpoint per event.
      this.k = 1 + (limit - 1) / (maxSlots - 1);
      // live checkpoints can never exceed floor(limit/k)
      long needed = limit / k + 1;
      this.slots = (int) (((needed + CHUNK - 1) / CHUNK) * CHUNK);
      this.chunks = new int[slots / CHUNK][];
      this.reporter = new StatusReporter(minReportIntervalMs);
    }

    @Override
    public boolean tryAcquire() {
      long nowMs = clock.getAsLong();
      // Lock-free deny while we know no capacity can have returned yet.
      if (exhausted && nowMs < retryAtMs && !reporter.isReportDue(nowMs)) {
        return false;
      }
      synchronized (lock) {
        // read the clock again under the lock: callers may get the lock in a different order than
        // their first read, and a stale time would move lastSeenMs backwards
        nowMs = clock.getAsLong();
        boolean allowed = acquireLocked(nowMs);
        // fire under the lock so that transitions are delivered in the order they were decided
        fire(reporter.update(!allowed, nowMs));
        return allowed;
      }
    }

    /**
     * Must be called with the monitor held.
     */
    private boolean acquireLocked(long nowMs) {
      // Idle for at least a whole window: everything expired. Reset (also avoids 32-bit wrap).
      if (seen && nowMs - lastSeenMs >= windowMs) {
        emitted = 0;
        expired = 0;
        exhausted = false;
      }
      lastSeenMs = nowMs;
      seen = true;
      // wraps, compared with wrap-safe subtraction below
      int now = (int) nowMs;
      expireOld(now);

      if (emitted - k * expired >= limit) {
        int oldest = readSlot(expired + 1);
        // oldest has age (now - oldest) < windowMs; it leaves the window windowMs after being set.
        retryAtMs = nowMs - (now - oldest) + windowMs;
        exhausted = true;
        return false;
      }

      exhausted = false;
      emitted++;
      if (emitted % k == 0) {
        writeSlot(emitted / k, now);
      }
      return true;
    }

    /**
     * Advances {@code expired} past every checkpoint that left the window. Amortized O(1).
     */
    private void expireOld(int now) {
      long checkpoints = emitted / k;
      while (expired < checkpoints && (now - readSlot(expired + 1)) >= windowMs) {
        expired++;
      }
    }

    private int readSlot(long checkpointNo) {
      int s = (int) (checkpointNo % slots);
      return chunks[s / CHUNK][s % CHUNK];
    }

    private void writeSlot(long checkpointNo, int value) {
      int s = (int) (checkpointNo % slots);
      int[] c = chunks[s / CHUNK];
      if (c == null) {
        c = chunks[s / CHUNK] = new int[CHUNK];
      }
      c[s % CHUNK] = value;
    }

    @Override
    public boolean hasCapacity() {
      if (!exhausted) {
        return true;
      }
      long nowMs = clock.getAsLong();
      // a due status report needs a tryAcquire call to be fired
      return nowMs >= retryAtMs || reporter.isReportDue(nowMs);
    }

    @Override
    public long usedUpperBound() {
      synchronized (lock) {
        return usedLocked(clock.getAsLong());
      }
    }

    @Override
    public void refreshStatus() {
      synchronized (lock) {
        long nowMs = clock.getAsLong();
        fire(reporter.refresh(usedLocked(nowMs) >= limit, nowMs));
      }
    }

    /**
     * Must be called with the monitor held.
     */
    private long usedLocked(long nowMs) {
      if (!seen || nowMs - lastSeenMs >= windowMs) {
        return 0;
      }
      expireOld((int) nowMs);
      return emitted - k * expired;
    }

    @Override
    public long toleranceEvents() {
      return k - 1;
    }

    @Override
    public String toString() {
      return "ProbeBudget{limit="
          + limit
          + ", unit="
          + unit
          + ", k="
          + k
          + ", slots="
          + slots
          + "}";
    }
  }
}
