// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/** Helper for synchronously bracketing untraced {@code Thread.sleep} intervals. */
public final class TaskBlockHelper {
  private static final LongAdder DROPPED_COMPLETIONS = new LongAdder();

  private TaskBlockHelper() {}

  /**
   * Number of TaskBlock intervals that were begun but never emitted (native rejection or the
   * profiling hook becoming unavailable between {@code begin} and {@code finish}). Exposed so tests
   * and diagnostics can distinguish this from "no events produced".
   */
  public static long droppedCompletions() {
    return DROPPED_COMPLETIONS.sum();
  }

  static ProfilingContextIntegration profiling() {
    try {
      return AgentTracer.get().getProfilingContext();
    } catch (Throwable ignored) {
      return null;
    }
  }

  static long begin(ProfilingContextIntegration profiling) {
    if (profiling == null) {
      return 0L;
    }
    try {
      return profiling.beginTaskBlock();
    } catch (Throwable ignored) {
      return 0L;
    }
  }

  static void finish(ProfilingContextIntegration profiling, long token) {
    if (profiling == null || token == 0L) {
      return;
    }
    try {
      if (!profiling.endTaskBlock(token, 0L, 0L) && token != EXIT_CALIBRATION_TOKEN) {
        DROPPED_COMPLETIONS.increment();
      }
    } catch (Throwable ignored) {
      DROPPED_COMPLETIONS.increment();
    }
  }

  /**
   * Token that makes ddprof calibrate instead of ending an interval; ddprof's {@code JavaProfiler}
   * has it.
   */
  static final long EXIT_CALIBRATION_TOKEN = 1L;

  /** Argument that makes each sleep variant report a calibration probe instead of sleeping. */
  static final long EXIT_CALIBRATION_TIME = Long.MIN_VALUE;

  private static final Object EXIT_CALIBRATION_DURATION = new Object();

  /** The thread running the probes; user calls with the sentinel argument keep their semantics. */
  private static volatile Thread calibratingThread;

  private static boolean isCalibrationProbe(long time) {
    return time == EXIT_CALIBRATION_TIME && calibratingThread == Thread.currentThread();
  }

  /**
   * Stands for the application call site of a rewritten sleep: ddprof starts the stacks of paired
   * exits at this frame. Each variant is probed through its public entry, as the application calls
   * it.
   */
  public static void ddprofExitStackMarker() throws InterruptedException {
    calibratingThread = Thread.currentThread();
    try {
      sleep(EXIT_CALIBRATION_TIME);
      sleep(EXIT_CALIBRATION_TIME, 0);
      sleep(TimeUnit.NANOSECONDS, EXIT_CALIBRATION_TIME);
      sleepDuration(EXIT_CALIBRATION_DURATION);
    } finally {
      calibratingThread = null;
    }
  }

  /** Brackets {@link Thread#sleep(long)} with a synchronous TaskBlock interval. */
  public static void sleep(long millis) throws InterruptedException {
    sleep(profiling(), millis);
  }

  static void sleep(ProfilingContextIntegration profiling, long millis)
      throws InterruptedException {
    if (millis <= 0) {
      if (isCalibrationProbe(millis)) {
        finish(profiling, EXIT_CALIBRATION_TOKEN);
        return;
      }
      Thread.sleep(millis);
      return;
    }
    long token = begin(profiling);
    try {
      Thread.sleep(millis);
    } finally {
      finish(profiling, token);
    }
  }

  /** Brackets {@link Thread#sleep(long, int)} with a synchronous TaskBlock interval. */
  public static void sleep(long millis, int nanos) throws InterruptedException {
    sleep(profiling(), millis, nanos);
  }

  static void sleep(ProfilingContextIntegration profiling, long millis, int nanos)
      throws InterruptedException {
    if (millis <= 0 && nanos <= 0) {
      if (isCalibrationProbe(millis)) {
        finish(profiling, EXIT_CALIBRATION_TOKEN);
        return;
      }
      Thread.sleep(millis, nanos);
      return;
    }
    long token = begin(profiling);
    try {
      Thread.sleep(millis, nanos);
    } finally {
      finish(profiling, token);
    }
  }

  /** Brackets {@link TimeUnit#sleep(long)} with a synchronous TaskBlock interval. */
  public static void sleep(TimeUnit unit, long timeout) throws InterruptedException {
    sleep(profiling(), unit, timeout);
  }

  static void sleep(ProfilingContextIntegration profiling, TimeUnit unit, long timeout)
      throws InterruptedException {
    if (timeout <= 0) {
      if (isCalibrationProbe(timeout)) {
        finish(profiling, EXIT_CALIBRATION_TOKEN);
        return;
      }
      unit.sleep(timeout);
      return;
    }
    long token = begin(profiling);
    try {
      unit.sleep(timeout);
    } finally {
      finish(profiling, token);
    }
  }

  /**
   * Brackets {@code Thread.sleep(Duration)} without linking {@code Duration} on JDKs where that
   * overload is unavailable.
   */
  public static void sleepDuration(Object duration) throws InterruptedException {
    sleepDuration(profiling(), duration);
  }

  static void sleepDuration(ProfilingContextIntegration profiling, Object duration)
      throws InterruptedException {
    if (duration == EXIT_CALIBRATION_DURATION) {
      finish(profiling, EXIT_CALIBRATION_TOKEN);
      return;
    }
    long token = begin(profiling);
    try {
      invokeDurationSleep(duration);
    } finally {
      finish(profiling, token);
    }
  }

  private static void invokeDurationSleep(Object duration) throws InterruptedException {
    MethodHandle sleep = DurationSleep.SLEEP;
    if (sleep == null) {
      throw new NoSuchMethodError("java.lang.Thread.sleep(java.time.Duration)");
    }
    try {
      sleep.invokeExact(duration);
    } catch (InterruptedException error) {
      throw error;
    } catch (RuntimeException | Error error) {
      throw error;
    } catch (Throwable error) {
      throw new IllegalStateException("Unexpected checked exception from Thread.sleep", error);
    }
  }

  private static final class DurationSleep {
    private static final MethodHandle SLEEP = findSleep();

    private static MethodHandle findSleep() {
      try {
        Class<?> duration = Class.forName("java.time.Duration", false, null);
        return MethodHandles.publicLookup()
            .findStatic(Thread.class, "sleep", MethodType.methodType(void.class, duration))
            .asType(MethodType.methodType(void.class, Object.class));
      } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException ignored) {
        return null;
      }
    }
  }
}
