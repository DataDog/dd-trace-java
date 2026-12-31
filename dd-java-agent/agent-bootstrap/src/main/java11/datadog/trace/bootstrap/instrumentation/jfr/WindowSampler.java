package datadog.trace.bootstrap.instrumentation.jfr;

import static datadog.trace.api.sampling.PerRecordingRateLimiter.samplingWindowsPerRecording;
import datadog.trace.api.profiling.ProfilingUploadPeriod;
import datadog.trace.api.sampling.AdaptiveSampler;
import java.time.Duration;
import jdk.jfr.Event;
import jdk.jfr.EventType;

public class WindowSampler<E extends Event> {
  private final Duration windowDuration;
  private final EventType sampleType;
  private volatile AdaptiveSampler sampler;
  // guarded by this
  private boolean started;
  private long uploadPeriodSeconds;

  protected WindowSampler(
      Duration windowDuration,
      int samplesPerWindow,
      int lookback,
      Class<E> eventType
  ) {
    this.windowDuration = windowDuration;
    sampler = newSampler(samplesPerWindow, lookback);
    sampleType = EventType.getEventType(eventType);
  }

  /**
   * Keeps the same number of samples per recording when the upload period changes, e.g. by remote
   * config, see {@link ProfilingUploadPeriod}.
   *
   * @param samplesPerRecording the maximum number of samples per recording
   * @param uploadPeriodSeconds the upload period this sampler was created for
   */
  protected final void followUploadPeriod(int samplesPerRecording, long uploadPeriodSeconds) {
    synchronized (this) {
      this.uploadPeriodSeconds = uploadPeriodSeconds;
    }
    ProfilingUploadPeriod.addListener(seconds -> onUploadPeriodChanged(samplesPerRecording, seconds));
  }

  private synchronized void onUploadPeriodChanged(int samplesPerRecording, long seconds) {
    if (seconds == uploadPeriodSeconds) {
      return;
    }
    uploadPeriodSeconds = seconds;
    int windows = samplingWindowsPerRecording(seconds, windowDuration);
    AdaptiveSampler newSampler = newSampler(samplesPerRecording / windows, windows);
    if (started) {
      newSampler.start();
    }
    // the previous sampler's window roll is scheduled weakly, so it ends once it is collected
    sampler = newSampler;
  }

  private AdaptiveSampler newSampler(int samplesPerWindow, int lookback) {
    return new AdaptiveSampler(windowDuration, samplesPerWindow, lookback, 16, false);
  }

  public synchronized void start() {
    started = true;
    sampler.start();
  }

  public boolean sample() {
    return sampleType.isEnabled() && sampler.sample();
  }
}
