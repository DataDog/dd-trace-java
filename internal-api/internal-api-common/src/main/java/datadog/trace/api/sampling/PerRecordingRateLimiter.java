package datadog.trace.api.sampling;

import datadog.trace.api.profiling.ProfilingUploadPeriod;
import java.time.Duration;
import java.time.temporal.ChronoUnit;

public class PerRecordingRateLimiter {

  private final Duration windowDuration;
  private final int limit;
  private final int budgetLookback;
  private volatile AdaptiveSampler sampler;

  /** Guarded by this. */
  private long recordingSeconds;

  public PerRecordingRateLimiter(Duration windowDuration, int limit, Duration recordingLength) {
    this(windowDuration, limit, recordingLength, 16);
  }

  public PerRecordingRateLimiter(
      Duration windowDuration, int limit, Duration recordingLength, int budgetLookback) {
    this.windowDuration = windowDuration;
    this.limit = limit;
    this.budgetLookback = budgetLookback;
    this.recordingSeconds = recordingLength.getSeconds();
    sampler = newSampler(recordingSeconds);
  }

  /**
   * Keeps the same limit per recording when the upload period changes, e.g. by remote config, see
   * {@link ProfilingUploadPeriod}.
   *
   * @return this
   */
  public PerRecordingRateLimiter followUploadPeriod() {
    ProfilingUploadPeriod.addListener(this::onUploadPeriodChanged);
    return this;
  }

  private synchronized void onUploadPeriodChanged(long seconds) {
    if (seconds == recordingSeconds) {
      return;
    }
    recordingSeconds = seconds;
    // the previous sampler's window roll is scheduled weakly, so it ends once it is collected
    sampler = newSampler(seconds);
  }

  private AdaptiveSampler newSampler(long recordingSeconds) {
    int lookback = samplingWindowsPerRecording(recordingSeconds, windowDuration);
    return new AdaptiveSampler(windowDuration, limit / lookback, lookback, budgetLookback, true);
  }

  public boolean permit() {
    return sampler.sample();
  }

  public static int samplingWindowsPerRecording(long uploadPeriodSeconds, Duration samplingWindow) {
    /*
     * Java8 doesn't have dividedBy#Duration so we have to implement poor man's version.
     * None of these durations should be big enough to warrant dealing with bigints.
     * We also do not care about nanoseconds here.
     */
    return (int)
        Math.min(
            Duration.of(uploadPeriodSeconds, ChronoUnit.SECONDS).toMillis()
                / samplingWindow.toMillis(),
            Integer.MAX_VALUE);
  }
}
