package com.datadog.debugger.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.datadog.debugger.util.ProbeBudget.Unit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ProbeBudgetTest {

  private static final long HOUR = 3_600_000L;

  /** Brute-force oracle: one timestamp per admitted event, window (t - W, t]. */
  private static final class Oracle {
    final ArrayDeque<Long> ts = new ArrayDeque<>();
    final long windowMs;

    Oracle(long windowMs) {
      this.windowMs = windowMs;
    }

    int countAt(long now) {
      while (!ts.isEmpty() && now - ts.peekFirst() >= windowMs) {
        ts.pollFirst();
      }
      return ts.size();
    }

    void admit(long now) {
      ts.addLast(now);
    }
  }

  /**
   * Random monotonic time advance sized so traffic is ~3x the limit per window (the cap is hit
   * constantly): mostly small steps, frequent zero-length bursts, rare idle gaps longer than the
   * window (forces expiry and the idle reset).
   */
  private static long advance(Random r, long windowMs, long limit) {
    long mean = Math.max(1, windowMs / (3 * limit));
    // idle gap about once per ~2 windows of traffic, quiet spell about 3 times per window
    if (r.nextInt((int) Math.min(Integer.MAX_VALUE, limit * 6)) == 0) {
      return windowMs / 2 + r.nextInt((int) windowMs); // can exceed the window: idle reset
    }
    if (r.nextInt((int) Math.min(Integer.MAX_VALUE, limit)) == 0) {
      return r.nextInt((int) Math.max(2, windowMs / 50)); // quiet spell
    }
    if (r.nextInt(100) < 30) {
      return 0; // burst at the same millisecond
    }
    return r.nextInt((int) (2 * mean) + 1);
  }

  static Stream<Arguments> oracleCases() {
    return Stream.of(
        arguments("exact HOUR limit=1000", 1_000L, Unit.HOUR, 1024, 0L, 1L),
        arguments("quantized HOUR limit=10000", 10_000L, Unit.HOUR, 1024, 0L, 2L),
        arguments("quantized HOUR tiny ring", 10_000L, Unit.HOUR, 64, 0xFFFF_FF00L, 3L),
        arguments(
            "quantized DAY limit=100000", 100_000L, Unit.DAY, 1024, Integer.MAX_VALUE - 100L, 4L),
        arguments("quantized DAY limit=250000 S=256", 250_000L, Unit.DAY, 256, 7_000_000_000L, 5L));
  }

  /**
   * Compares against the oracle. For every call: budget-allowed implies oracle-allowed (never over
   * the limit), and when the oracle would allow but the budget denies, the true window count must
   * be within {@code toleranceEvents} of the limit.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("oracleCases")
  void matchesOracleWithinTolerance(
      String name, long limit, Unit unit, int maxSlots, long clockBase, long seed) {
    AtomicLong now = new AtomicLong(clockBase);
    ProbeBudget b = ProbeBudget.create(limit, unit, null, now::get, maxSlots, 60_000L);
    Oracle o = new Oracle(unit.windowMillis());
    Random r = new Random(seed);
    long tol = b.toleranceEvents();
    long calls = Math.max(400_000L, 10 * limit);
    for (long i = 0; i < calls; i++) {
      now.addAndGet(advance(r, unit.windowMillis(), limit));
      long t = now.get();
      int n = o.countAt(t);
      boolean oracleAllows = n < limit;
      if (b.tryAcquire()) {
        assertTrue(oracleAllows, "admitted beyond the limit at call " + i + " n=" + n);
        o.admit(t);
      } else if (oracleAllows) {
        long lag = limit - n; // free slots the oracle still had
        assertTrue(lag <= tol, "under-use " + lag + " > tolerance " + tol + " at call " + i);
      }
      int count = o.countAt(t);
      assertTrue(count <= limit, "true window count exceeded limit");
      long upper = b.usedUpperBound();
      assertTrue(upper >= count, "usedUpperBound below true count");
      assertTrue(upper - count <= tol, "usedUpperBound overshoots tolerance");
    }
  }

  /** Tolerance 0 => decisions must be identical to the brute-force oracle. */
  @ParameterizedTest
  @ValueSource(longs = {0L, 0xFFFF_F000L, Integer.MAX_VALUE - 5_000L, 5_000_000_000L})
  void exactDecisionsIdenticalToOracle(long clockBase) {
    AtomicLong now = new AtomicLong(clockBase);
    long limit = 500;
    ProbeBudget b = ProbeBudget.create(limit, Unit.HOUR, null, now::get, 1024, 60_000L);
    assertEquals(0, b.toleranceEvents(), "expected exact mode");
    Oracle o = new Oracle(HOUR);
    Random r = new Random(42);
    for (int i = 0; i < 300_000; i++) {
      now.addAndGet(advance(r, HOUR, limit));
      long t = now.get();
      boolean expect = o.countAt(t) < limit;
      boolean got = b.tryAcquire();
      assertEquals(expect, got, "exact decision mismatch at " + i);
      if (got) {
        o.admit(t);
      }
    }
  }

  @Test
  void idleLongerThanIntRangeRecovers() {
    AtomicLong now = new AtomicLong(1_000);
    ProbeBudget b = ProbeBudget.create(10, Unit.DAY, null, now::get, 1024, 60_000L);
    for (int i = 0; i < 10; i++) {
      assertTrue(b.tryAcquire(), "should admit " + i);
    }
    assertFalse(b.tryAcquire(), "11th must be denied");
    // 40 days idle: much larger than 2^31 ms (24.8 days); must not stay stuck
    now.addAndGet(40L * 86_400_000L);
    assertTrue(b.hasCapacity(), "capacity must be back after a long idle period");
    for (int i = 0; i < 10; i++) {
      assertTrue(b.tryAcquire(), "should admit after idle " + i);
    }
    assertFalse(b.tryAcquire(), "must deny again");
  }

  @Test
  void slidingNotFixedWindow() {
    // 100/hour: 100 events at minute 59, then at minute 61 only those older than 60 min leave.
    AtomicLong now = new AtomicLong(0);
    ProbeBudget b = ProbeBudget.create(100, Unit.HOUR, null, now::get, 1024, 60_000L);
    now.set(59 * 60_000L);
    for (int i = 0; i < 100; i++) {
      assertTrue(b.tryAcquire(), "burst " + i);
    }
    now.set(61 * 60_000L); // a fixed-hour window would have reset at minute 60
    assertFalse(
        b.tryAcquire(), "no burst at the top of the hour: still within 60 min of the burst");
    now.set(59 * 60_000L + HOUR); // exactly 60 min after the burst
    assertTrue(b.tryAcquire(), "capacity returns exactly one window later");
  }

  @Test
  void totalUnderContention() throws Exception {
    ProbeBudget b = ProbeBudget.create(1_000, Unit.TOTAL, null);
    AtomicInteger ok = new AtomicInteger();
    runConcurrently(
        8,
        () -> {
          for (int i = 0; i < 10_000; i++) {
            if (b.tryAcquire()) {
              ok.incrementAndGet();
            }
          }
        });
    assertEquals(1_000, ok.get());
    assertFalse(b.hasCapacity(), "TOTAL must report no capacity");
  }

  /** Frozen clock: with 8 threads at most {@code limit} events may ever be admitted. */
  @ParameterizedTest
  @ValueSource(longs = {777, 10_000, 250_000})
  void concurrency(long limit) throws Exception {
    AtomicLong now = new AtomicLong(123_456);
    ProbeBudget b = ProbeBudget.create(limit, Unit.HOUR, null, now::get, 1024, 60_000L);
    AtomicLong ok = new AtomicLong();
    runConcurrently(
        8,
        () -> {
          long local = 0;
          for (long i = 0; i < limit; i++) {
            if (b.tryAcquire()) {
              local++;
            }
          }
          ok.addAndGet(local);
        });
    long tol = b.toleranceEvents();
    assertTrue(ok.get() <= limit, "concurrent over-admission: " + ok.get() + " > " + limit);
    assertTrue(ok.get() >= limit - tol, "concurrent under-use beyond tolerance: " + ok.get());
  }

  @Test
  void statusDiagnosticsOncePerExhaustionAndFlapDamped() {
    AtomicLong now = new AtomicLong(0);
    List<String> events = new ArrayList<>();
    ProbeBudget.Listener l =
        new ProbeBudget.Listener() {
          @Override
          public void onBudgetExceeded(ProbeBudget budget) {
            events.add("EXCEEDED@" + now.get());
          }

          @Override
          public void onEmitting(ProbeBudget budget) {
            events.add("EMITTING@" + now.get());
          }
        };
    // 3 events/hour, flap damping 10 minutes
    ProbeBudget b = ProbeBudget.create(3, Unit.HOUR, l, now::get, 1024, 600_000L);
    for (int i = 0; i < 3; i++) {
      b.tryAcquire();
    }
    for (int i = 0; i < 1000; i++) {
      b.tryAcquire(); // thousands of drops -> a single diagnostic
    }
    assertEquals(1, events.size(), "once: " + events);
    assertTrue(events.get(0).startsWith("EXCEEDED"), "once: " + events);
    now.set(HOUR); // capacity returns
    assertTrue(b.tryAcquire(), "should emit again");
    assertEquals(2, events.size(), "emitting: " + events);
    assertTrue(events.get(1).startsWith("EMITTING"), "emitting: " + events);
    // flap quickly: 2 more admits, then denial within the damping interval is NOT reported yet
    b.tryAcquire();
    b.tryAcquire();
    assertFalse(b.tryAcquire(), "exhausted again");
    assertEquals(2, events.size(), "throttled flip must not be reported yet: " + events);
    now.set(HOUR + 700_000L); // damping elapsed; still within window so still exhausted
    assertFalse(b.tryAcquire(), "still exhausted");
    assertEquals(3, events.size(), "deferred: " + events);
    assertTrue(events.get(2).startsWith("EXCEEDED"), "deferred: " + events);
  }

  @Test
  void refreshStatusReportsThrottledRecoveryWithoutTraffic() {
    AtomicLong now = new AtomicLong(0);
    List<String> events = new ArrayList<>();
    ProbeBudget.Listener l =
        new ProbeBudget.Listener() {
          @Override
          public void onBudgetExceeded(ProbeBudget budget) {
            events.add("EXCEEDED@" + now.get());
          }

          @Override
          public void onEmitting(ProbeBudget budget) {
            events.add("EMITTING@" + now.get());
          }
        };
    // 3 events/hour, status flips reported at most once per minute
    ProbeBudget b = ProbeBudget.create(3, Unit.HOUR, l, now::get, 1024, 60_000L);
    assertTrue(b.tryAcquire());
    assertTrue(b.tryAcquire());
    now.set(HOUR - 30_000L);
    assertTrue(b.tryAcquire());
    now.set(HOUR - 20_000L);
    assertFalse(b.tryAcquire());
    assertEquals(1, events.size(), "exceeded: " + events);
    // the first 2 events left the window: capacity is back, but within the report interval
    now.set(HOUR + 1);
    assertTrue(b.tryAcquire());
    assertEquals(1, events.size(), "throttled flip must not be reported yet: " + events);
    // no more traffic: only a refresh can report the recovery, once the interval elapsed
    now.set(HOUR + 10_000L);
    b.refreshStatus();
    assertEquals(1, events.size(), "still throttled: " + events);
    now.set(HOUR + 50_000L);
    b.refreshStatus();
    assertEquals(2, events.size(), "recovery reported: " + events);
    assertEquals("EMITTING@" + (HOUR + 50_000L), events.get(1));
    b.refreshStatus();
    assertEquals(2, events.size(), "reported once: " + events);
  }

  @Test
  void refreshStatusKeepsExceededWhileExhausted() {
    AtomicLong now = new AtomicLong(0);
    List<String> events = new ArrayList<>();
    ProbeBudget.Listener l =
        new ProbeBudget.Listener() {
          @Override
          public void onBudgetExceeded(ProbeBudget budget) {
            events.add("EXCEEDED");
          }

          @Override
          public void onEmitting(ProbeBudget budget) {
            events.add("EMITTING");
          }
        };
    ProbeBudget b = ProbeBudget.create(2, Unit.HOUR, l, now::get, 1024, 0L);
    b.tryAcquire();
    b.tryAcquire();
    assertFalse(b.tryAcquire());
    now.set(HOUR - 1);
    b.refreshStatus();
    assertEquals(1, events.size(), "still exhausted: " + events);
    now.set(HOUR);
    b.refreshStatus();
    assertEquals(2, events.size(), "window elapsed: " + events);
    assertEquals("EMITTING", events.get(1));
  }

  @Test
  void admissionUsesClockReadUnderLock() {
    // first read of each call is the lock-free pre-check, second one is under the lock
    ArrayDeque<Long> reads = new ArrayDeque<>(Arrays.asList(0L, 1_000L));
    AtomicLong last = new AtomicLong();
    LongSupplier clock =
        () -> {
          Long next = reads.pollFirst();
          if (next != null) {
            last.set(next);
          }
          return last.get();
        };
    ProbeBudget b = ProbeBudget.create(2, Unit.HOUR, null, clock, 1024, 60_000L);
    // stale pre-check read (0), admitted at the time read under the lock (1000)
    assertTrue(b.tryAcquire());
    assertTrue(b.tryAcquire());
    // the first event is still in the window at HOUR + 500 only if it was admitted at 1000
    last.set(HOUR + 500);
    assertFalse(b.tryAcquire(), "an event admitted at 1000 is still in the window");
  }

  @Test
  void refreshStatusDoesNotReportExhaustionWithoutDrop() {
    AtomicLong now = new AtomicLong(0);
    List<String> events = new ArrayList<>();
    ProbeBudget b = ProbeBudget.create(2, Unit.HOUR, recorder(events, now), now::get, 1024, 0L);
    assertTrue(b.tryAcquire());
    assertTrue(b.tryAcquire());
    b.refreshStatus();
    assertTrue(events.isEmpty(), "used up to the limit but nothing dropped: " + events);
  }

  @Test
  void refreshStatusDeliversThrottledExhaustionAfterRecovery() {
    AtomicLong now = new AtomicLong(0);
    List<String> events = new ArrayList<>();
    ProbeBudget b =
        ProbeBudget.create(1, Unit.HOUR, recorder(events, now), now::get, 1024, 60_000L);
    assertTrue(b.tryAcquire());
    assertFalse(b.tryAcquire());
    now.set(HOUR);
    assertTrue(b.tryAcquire());
    assertEquals(Arrays.asList("EXCEEDED@0", "EMITTING@" + HOUR), events);
    // denied within the report interval: the exhaustion is throttled
    now.set(HOUR + 1_000L);
    assertFalse(b.tryAcquire());
    assertEquals(2, events.size(), "throttled: " + events);
    // no more traffic: only a refresh can deliver it, once the interval elapsed
    now.set(HOUR + 30_000L);
    b.refreshStatus();
    assertEquals(2, events.size(), "still throttled: " + events);
    now.set(HOUR + 61_000L);
    b.refreshStatus();
    assertEquals(
        Arrays.asList("EXCEEDED@0", "EMITTING@" + HOUR, "EXCEEDED@" + (HOUR + 61_000L)), events);
  }

  private static ProbeBudget.Listener recorder(List<String> events, AtomicLong now) {
    return new ProbeBudget.Listener() {
      @Override
      public void onBudgetExceeded(ProbeBudget budget) {
        events.add("EXCEEDED@" + now.get());
      }

      @Override
      public void onEmitting(ProbeBudget budget) {
        events.add("EMITTING@" + now.get());
      }
    };
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void rejectsNonPositiveLimit(long bad) {
    assertThrows(
        IllegalArgumentException.class, () -> ProbeBudget.fromDefinition(bad, "HOUR", null));
  }

  @Test
  void rejectsUnknownUnit() {
    assertThrows(
        IllegalArgumentException.class, () -> ProbeBudget.fromDefinition(10L, "WEEK", null));
  }

  @ParameterizedTest
  @EnumSource(
      value = Unit.class,
      names = {"HOUR", "DAY"})
  void maxLimitDoesNotOverflowRingSizing(Unit unit) {
    ProbeBudget b = ProbeBudget.create(Long.MAX_VALUE, unit, null);
    assertTrue(b.tryAcquire());
    assertEquals(1, b.usedUpperBound());
    assertTrue(b.toString().contains("slots=1024"), b.toString());
  }

  @Test
  void strideIsExactBelowRingCapacity() {
    assertEquals(0, ProbeBudget.create(1023, Unit.HOUR, null).toleranceEvents());
    assertEquals(1, ProbeBudget.create(1024, Unit.HOUR, null).toleranceEvents());
  }

  @Test
  void defaults() {
    ProbeBudget d = ProbeBudget.fromDefinition(null, null, null);
    assertEquals(10_000, d.limit());
    assertEquals(Unit.HOUR, d.unit());
    ProbeBudget p = ProbeBudget.fromDefinition(null, "day", null);
    assertEquals(10_000, p.limit());
    assertEquals(Unit.DAY, p.unit());
  }

  private static void runConcurrently(int threads, Runnable r) throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    List<Thread> ts = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      Thread t =
          new Thread(() -> {
            try {
              start.await();
            } catch (InterruptedException e) {
              return;
            }
            r.run();
          });
      t.start();
      ts.add(t);
    }
    start.countDown();
    for (Thread t : ts) {
      t.join();
    }
  }
}
