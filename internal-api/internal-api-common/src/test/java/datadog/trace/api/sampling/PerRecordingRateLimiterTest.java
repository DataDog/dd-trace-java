package datadog.trace.api.sampling;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.api.profiling.ProfilingUploadPeriod;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

public class PerRecordingRateLimiterTest {
  @Test
  public void testLimitApplied() {
    Duration window = Duration.ofMillis(100);
    int limit = 20;
    Duration recordingDurationSeconds = Duration.ofSeconds(1);
    PerRecordingRateLimiter rateLimiter =
        new PerRecordingRateLimiter(window, limit, recordingDurationSeconds, 5);
    // no rate limiting is applied during the first window
    int[] slots = new int[(int) (recordingDurationSeconds.toMillis() / window.toMillis())];
    long start = System.nanoTime();
    while (true) {
      int slot = (int) (NANOSECONDS.toMillis(System.nanoTime() - start) / window.toMillis());
      if (slot >= slots.length) {
        break;
      }
      if (rateLimiter.permit()) {
        slots[slot]++;
      }
    }
    assertTrue(Arrays.stream(slots).max().orElse(limit + 1) <= limit);
    assertTrue(Arrays.stream(slots).sum() <= 2 * limit);
  }

  @Test
  public void testSameUploadPeriodKeepsTheSampler() {
    try {
      // windows long enough not to roll during the test, so the used budget is not restored
      PerRecordingRateLimiter rateLimiter = new PerRecordingRateLimiter(
          Duration.ofSeconds(10),
          100,
          Duration.ofSeconds(100)
      )
        .followUploadPeriod();
      int permits = 0;
      while (rateLimiter.permit() && permits < 10_000) {
        permits++;
      }
      assertFalse(rateLimiter.permit(), "budget used up");

      ProfilingUploadPeriod.set(100);
      // a new sampler would have a new budget
      assertFalse(rateLimiter.permit());
    } finally {
      ProfilingUploadPeriod.reset();
    }
  }

  @Test
  public void testLimitFollowsTheUploadPeriod() {
    try {
      // 10 windows per recording of 1 second: 1 sample per window
      PerRecordingRateLimiter rateLimiter = new PerRecordingRateLimiter(
          Duration.ofMillis(100),
          10,
          Duration.ofSeconds(1)
      )
        .followUploadPeriod();
      assertTrue(rateLimiter.permit());
      // 20 windows per recording of 2 seconds: no sample left per window for a limit of 10
      ProfilingUploadPeriod.set(2);

      assertFalse(rateLimiter.permit());
    } finally {
      ProfilingUploadPeriod.reset();
    }
  }
}
