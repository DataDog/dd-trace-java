// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tells ddprof how many instrumentation frames sit above the application in park and sleep exits,
 * so the TaskBlock stacks it captures there start at {@code LockSupport.park*} and at the sleeping
 * call site. The count varies by JDK because the exits reach ddprof through method handles.
 *
 * <p>Each probe takes the call chain of a real exit, ending in a method named {@code
 * ddprofExitStackMarker}. An older ddprof ignores it: it is an exit with no interval to close.
 */
public final class ExitStackCalibration {
  private static final AtomicBoolean PARK_CALIBRATED = new AtomicBoolean();
  private static final AtomicBoolean PAIRED_CALIBRATED = new AtomicBoolean();

  private ExitStackCalibration() {}

  /** Calibrates the park exits once per JVM, as soon as ddprof is loaded. Never throws. */
  public static void calibratePark(ProfilingContextIntegration profiling) {
    if (profiling == null || !PARK_CALIBRATED.compareAndSet(false, true)) {
      return;
    }
    try {
      LockSupportHelper.ddprofExitStackMarker(profiling);
    } catch (Throwable ignored) {
    }
  }

  /**
   * Calibrates the exits not done yet; call it once the tracer exposes {@code profiling}, because
   * the sleep probes reach it through the tracer like the rewritten calls do. Never throws.
   */
  public static void calibrate(ProfilingContextIntegration profiling) {
    calibratePark(profiling);
    if (profiling == null || AgentTracer.get().getProfilingContext() != profiling) {
      return;
    }
    if (!PAIRED_CALIBRATED.compareAndSet(false, true)) {
      return;
    }
    try {
      TaskBlockHelper.ddprofExitStackMarker();
    } catch (Throwable ignored) {
    }
  }

  // Lets tests calibrate again; production never resets.
  static void resetForTest() {
    PARK_CALIBRATED.set(false);
    PAIRED_CALIBRATED.set(false);
  }
}
