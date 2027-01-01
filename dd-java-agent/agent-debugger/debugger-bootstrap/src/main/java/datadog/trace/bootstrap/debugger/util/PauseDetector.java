package datadog.trace.bootstrap.debugger.util;

import static datadog.trace.util.AgentThreadFactory.AgentThread.DEBUGGER_PAUSE_DETECTOR;
import static datadog.trace.util.AgentThreadFactory.newAgentThread;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.api.time.TimeSource;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Detects hiccups of the process, mainly JVM stop-the-world events like GCs, and accumulates their
 * duration.
 *
 * <p>A daemon thread repeatedly sleeps {@link #SLEEP_MS} and measures the actual sleep time with
 * {@link System#currentTimeMillis()}. When the measured time exceeds the expected one by at least
 * {@link #SKEW_THRESHOLD_MS}, the whole skew is added to {@link #getTotalPauseMs()}.
 *
 * <p>A pause is only accounted once the detector thread wakes up after it, so a pause still in
 * progress is not visible yet.
 *
 * <p>The shared detector is started explicitly with {@link #start()} from an agent thread, never
 * lazily from an application thread: a thread created by an application thread would inherit its
 * {@link InheritableThreadLocal} values and could keep them reachable for the JVM lifetime.
 *
 * <p>The detector starts suspended: its thread is parked and does not wake up every {@link
 * #SLEEP_MS} until {@link #resume()} is called. {@link #suspend()} parks it again. Both can be
 * called from any thread, they never create a thread. Time spent suspended is not counted as a
 * pause.
 */
public class PauseDetector {
  private static final Logger LOGGER = LoggerFactory.getLogger(PauseDetector.class);
  static final long SLEEP_MS = 1;
  static final long SKEW_THRESHOLD_MS = 2;

  /**
   * Sleeps the detector thread, replaceable in tests to simulate pauses.
   */
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private static final AtomicBoolean STARTED = new AtomicBoolean();
  private static final AtomicReference<PauseDetector> INSTANCE = new AtomicReference<>();
  private final Sleeper sleeper;
  private final TimeSource timeSource;
  private final AtomicLong totalPauseMs = new AtomicLong();
  private volatile boolean suspended = true;
  private volatile Thread thread;

  PauseDetector() {
    this(Thread::sleep);
  }

  PauseDetector(Sleeper sleeper) {
    this(sleeper, SystemTimeSource.INSTANCE);
  }

  /**
   * @param timeSource source of the current time in milliseconds, replaceable in tests to control
   *     the measured sleep times
   */
  PauseDetector(Sleeper sleeper, TimeSource timeSource) {
    this.sleeper = sleeper;
    this.timeSource = timeSource;
  }

  /**
   * Starts the shared detector, only the first call has an effect. Must be called from an agent
   * thread. A failure to start the detector thread is logged and leaves {@link #get()} returning
   * {@code null}.
   */
  public static void start() {
    start(Thread::sleep);
  }

  // visible for testing
  static void start(Sleeper sleeper) {
    if (!STARTED.compareAndSet(false, true)) {
      return;
    }
    PauseDetector detector = new PauseDetector(sleeper);
    try {
      Thread detectorThread = newAgentThread(DEBUGGER_PAUSE_DETECTOR, detector::run);
      detector.thread = detectorThread;
      // published before starting so that a detector dying right away is unpublished by run()
      INSTANCE.set(detector);
      detectorThread.start();
    } catch (Throwable t) {
      INSTANCE.compareAndSet(detector, null);
      LOGGER.debug("Failed to start pause detector, wall-clock timeouts are not compensated", t);
    }
  }

  /**
   * Returns the shared detector, or {@code null} if it has not been started, failed to start or
   * stopped (interrupted or failed).
   */
  public static PauseDetector get() {
    return INSTANCE.get();
  }

  /**
   * Stops and forgets the shared detector so that tests do not leak it to each other.
   */
  // visible for testing
  static void resetForTesting() {
    PauseDetector detector = INSTANCE.getAndSet(null);
    if (detector != null) {
      Thread t = detector.thread;
      if (t != null) {
        t.interrupt();
      }
    }
    STARTED.set(false);
  }

  /**
   * Resumes pause detection: the detector thread starts sleeping and measuring again.
   */
  public void resume() {
    LOGGER.debug("resume PauseDetector");
    suspended = false;
    Thread t = thread;
    if (t != null) {
      LockSupport.unpark(t);
    }
  }

  /**
   * Suspends pause detection: the detector thread parks after its current sleep.
   */
  public void suspend() {
    suspended = true;
    LOGGER.debug("suspend PauseDetector");
  }

  /**
   * Returns whether pause detection is suspended.
   */
  boolean isSuspended() {
    return suspended;
  }

  /**
   * Returns the accumulated pause time in milliseconds since the detector started.
   */
  public long getTotalPauseMs() {
    return totalPauseMs.get();
  }

  /**
   * Records one measured sleep, accumulating its skew when it is a hiccup.
   */
  void onSleep(long elapsedMs) {
    long skew = elapsedMs - SLEEP_MS;
    if (skew >= SKEW_THRESHOLD_MS) {
      // published before logging so that a stalled log write does not delay compensation
      totalPauseMs.addAndGet(skew);
      LOGGER.debug("Detected skew of {}ms", skew);
    }
  }

  /**
   * Detector loop, exits when the running thread is interrupted. However it exits, interrupted or
   * failing unexpectedly (the failure is logged), the shared detector is unpublished so that new
   * timeout checkers fall back to uncompensated wall-clock time instead of reading a frozen total.
   */
  void run() {
    try {
      detectPauses();
    } catch (Throwable t) {
      LOGGER.debug("Pause detector failed, wall-clock timeouts are no longer compensated", t);
    } finally {
      INSTANCE.compareAndSet(this, null);
    }
  }

  private void detectPauses() {
    // published before reading suspended so that resume() either sees the thread to unpark or
    // this loop sees suspended == false
    thread = Thread.currentThread();
    while (!Thread.currentThread().isInterrupted()) {
      if (suspended) {
        // loop again on spurious wake-ups; returns on interrupt
        LockSupport.park(this);
        continue;
      }
      // baseline taken after any suspension so that time spent parked is not counted as a pause
      long before = timeSource.getCurrentTimeMillis();
      try {
        sleeper.sleep(SLEEP_MS);
      } catch (InterruptedException e) {
        return;
      }
      long elapsedMs = timeSource.getCurrentTimeMillis() - before;
      if (!suspended) {
        // drop a measurement overlapping a suspend
        onSleep(elapsedMs);
      }
    }
  }
}
