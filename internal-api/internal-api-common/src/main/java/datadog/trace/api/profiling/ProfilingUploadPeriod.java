package datadog.trace.api.profiling;

import datadog.trace.api.internal.VisibleForTesting;
import java.util.ArrayList;
import java.util.List;

/**
 * How often the profiles are uploaded, which remote config can change while the application runs.
 * The samplers that limit the events of each profile follow it, see {@link #addListener}.
 */
public final class ProfilingUploadPeriod {
  /**
   * Notified when the upload period changes.
   */
  @FunctionalInterface
  public interface Listener {
    void onUploadPeriodChanged(long seconds);
  }

  private static final Object LOCK = new Object();
  /**
   * Guarded by {@link #LOCK}.
   */
  private static final List<Listener> LISTENERS = new ArrayList<>();
  /**
   * 0 until the profiler sets it. Guarded by {@link #LOCK}.
   */
  private static long seconds;

  private ProfilingUploadPeriod() {
  }

  /**
   * Sets the upload period of the recording that starts, and notifies the listeners if it changed.
   * A period shorter than a second is ignored.
   */
  public static void set(long newSeconds) {
    synchronized (LOCK) {
      if (newSeconds <= 0 || newSeconds == seconds) {
        return;
      }
      seconds = newSeconds;
      for (Listener listener : LISTENERS) {
        listener.onUploadPeriodChanged(newSeconds);
      }
    }
  }

  /**
   * Adds a listener, and notifies it of the upload period right away if the profiler set it.
   */
  public static void addListener(Listener listener) {
    synchronized (LOCK) {
      LISTENERS.add(listener);
      if (seconds > 0) {
        listener.onUploadPeriodChanged(seconds);
      }
    }
  }

  @VisibleForTesting
  public static void reset() {
    synchronized (LOCK) {
      LISTENERS.clear();
      seconds = 0;
    }
  }
}
