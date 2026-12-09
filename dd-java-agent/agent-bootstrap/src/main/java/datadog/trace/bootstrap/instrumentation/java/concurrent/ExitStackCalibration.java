// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;

/**
 * Tells ddprof how many instrumentation frames sit above the application in park and sleep exits,
 * so the TaskBlock stacks it captures there start at {@code LockSupport.park*} and at the sleeping
 * call site. The count varies by JDK because the exits reach ddprof through method handles.
 *
 * <p>Each probe takes the call chain of a real exit, ending in a method named {@code
 * ddprofExitStackMarker} instead of the advice or the application. An older ddprof ignores the
 * probe: it treats it as an exit that has no interval to close.
 */
public final class ExitStackCalibration {
  private ExitStackCalibration() {}

  /** Calibrates ddprof once; call it after the profiler started. Never throws. */
  public static void calibrate(ProfilingContextIntegration profiling) {
    if (profiling == null) {
      return;
    }
    try {
      LockSupportHelper.ddprofExitStackMarker(profiling);
      TaskBlockHelper.ddprofExitStackMarker(profiling);
    } catch (Throwable ignored) {
    }
  }
}
