package datadog.trace.bootstrap.debugger.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

public class PauseDetectorTest {
  private final AtomicInteger sleeps = new AtomicInteger();
  // fake clock: each sleep advances it by exactly the requested time, plus any injected pause
  private final AtomicLong clockMs = new AtomicLong();
  private final AtomicLong nextPauseMs = new AtomicLong();
  private Thread detectorThread;

  @AfterEach
  void tearDown() throws InterruptedException {
    if (detectorThread != null) {
      detectorThread.interrupt();
      detectorThread.join(TimeUnit.SECONDS.toMillis(5));
    }
    PauseDetector.resetForTesting();
  }

  @Test
  public void startsSuspended() throws InterruptedException {
    PauseDetector pauseDetector = startDetector();
    assertTrue(pauseDetector.isSuspended());
    waitUntil(() -> detectorThread.getState() == Thread.State.WAITING);
    assertEquals(0, sleeps.get());
  }

  @Test
  public void resumeAndSuspend() throws InterruptedException {
    PauseDetector pauseDetector = startDetector();
    pauseDetector.resume();
    assertFalse(pauseDetector.isSuspended());
    waitUntil(() -> sleeps.get() > 10);
    pauseDetector.suspend();
    assertTrue(pauseDetector.isSuspended());
    // at most the sleep in progress completes after suspend
    waitUntil(() -> detectorThread.getState() == Thread.State.WAITING);
    int sleepsWhenSuspended = sleeps.get();
    Thread.sleep(50);
    assertEquals(sleepsWhenSuspended, sleeps.get());
    pauseDetector.resume();
    waitUntil(() -> sleeps.get() > sleepsWhenSuspended);
  }

  @Test
  public void suspensionNotCountedAsPause() throws InterruptedException {
    PauseDetector pauseDetector = startDetector();
    pauseDetector.resume();
    waitUntil(() -> sleeps.get() > 10);
    pauseDetector.suspend();
    waitUntil(() -> detectorThread.getState() == Thread.State.WAITING);
    // 200ms pass while the detector is parked
    clockMs.addAndGet(200);
    pauseDetector.resume();
    int sleepsAfterResume = sleeps.get();
    waitUntil(() -> sleeps.get() > sleepsAfterResume + 10);
    // the fake clock only advances by the sleep time, so any pause would be suspended time
    assertEquals(0, pauseDetector.getTotalPauseMs());
  }

  @Test
  public void pauseIsAccounted() throws InterruptedException {
    PauseDetector pauseDetector = startDetector();
    pauseDetector.resume();
    waitUntil(() -> sleeps.get() > 10);
    assertEquals(0, pauseDetector.getTotalPauseMs());
    nextPauseMs.set(50);
    waitUntil(() -> pauseDetector.getTotalPauseMs() == 50);
  }

  @Test
  public void interruptStopsSuspendedDetector() throws InterruptedException {
    startDetector();
    waitUntil(() -> detectorThread.getState() == Thread.State.WAITING);
    detectorThread.interrupt();
    detectorThread.join(TimeUnit.SECONDS.toMillis(5));
    assertFalse(detectorThread.isAlive());
  }

  @Test
  public void failingDetectorIsUnpublished() throws InterruptedException {
    PauseDetector.start(millis -> {
      throw new IllegalStateException("sleeper failure");
    });
    PauseDetector pauseDetector = PauseDetector.get();
    assertNotNull(pauseDetector);
    pauseDetector.resume();
    // the detector thread dies on the first sleep and unpublishes itself
    waitUntil(() -> PauseDetector.get() == null);
    Config config = mock(Config.class);
    when(config.getDynamicInstrumentationTimeoutCheckerMode())
        .thenReturn(TimeoutChecker.WALL_PAUSE_DETECTOR);
    TimeoutChecker timeoutChecker = TimeoutChecker.create(config, Duration.ofMillis(50));
    assertFalse(((WallTimeoutChecker) timeoutChecker).isCompensatingPauses());
  }

  @Test
  public void interruptedDetectorIsUnpublished() throws InterruptedException {
    AtomicReference<Thread> sharedDetectorThread = new AtomicReference<>();
    PauseDetector.start(millis -> {
      sharedDetectorThread.set(Thread.currentThread());
      Thread.sleep(millis);
    });
    PauseDetector pauseDetector = PauseDetector.get();
    assertNotNull(pauseDetector);
    pauseDetector.resume();
    waitUntil(() -> sharedDetectorThread.get() != null);
    sharedDetectorThread.get().interrupt();
    waitUntil(() -> PauseDetector.get() == null);
    sharedDetectorThread.get().join(TimeUnit.SECONDS.toMillis(5));
    assertFalse(sharedDetectorThread.get().isAlive());
  }

  @Test
  public void resetForTestingStopsSharedDetector() throws InterruptedException {
    PauseDetector.start(Thread::sleep);
    assertNotNull(PauseDetector.get());
    PauseDetector.resetForTesting();
    assertNull(PauseDetector.get());
    // can be started again after a reset
    PauseDetector.start(Thread::sleep);
    assertNotNull(PauseDetector.get());
  }

  private PauseDetector startDetector() {
    PauseDetector pauseDetector =
        new PauseDetector(
            millis -> {
              Thread.sleep(millis);
              clockMs.addAndGet(millis + nextPauseMs.getAndSet(0));
              sleeps.incrementAndGet();
            },
            clockMs::get);
    detectorThread = new Thread(pauseDetector::run, "test-pause-detector");
    detectorThread.setDaemon(true);
    detectorThread.start();
    return pauseDetector;
  }

  private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "condition not met within 5s");
      Thread.sleep(1);
    }
  }
}
