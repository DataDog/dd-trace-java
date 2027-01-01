package com.datadog.debugger.agent;

import com.datadog.debugger.probe.ExceptionProbe;
import com.datadog.debugger.probe.LogProbe;
import datadog.trace.bootstrap.debugger.util.PauseDetector;

/**
 * Runs the {@link PauseDetector} only while probes evaluating conditions or templates under a
 * {@link datadog.trace.bootstrap.debugger.util.TimeoutChecker} are installed: log probes, span
 * decoration probes and trigger probes. Otherwise the detector is suspended, so its thread does not
 * wake up every millisecond.
 *
 * <p>Exception Replay probes are not counted on purpose: their only condition is a trivial {@code
 * true} and they have no template, so the evaluation timeout is not at risk. This also keeps the
 * detector off in applications where Exception Replay is the only feature producing probes. The
 * trade-off is that they still freeze and serialize snapshots under a capture timeout, so when only
 * Exception Replay probes are installed, those capture timeouts are not compensated for JVM pauses.
 */
public class PauseDetectorProbeListener implements ProbeConfigurationListener {
  private final PauseDetector pauseDetector;

  public PauseDetectorProbeListener(PauseDetector pauseDetector) {
    this.pauseDetector = pauseDetector;
  }

  @Override
  public void beforeApply(Configuration previous, Configuration current) {
    // resume before instrumentation so the detector runs when the new probes execute
    if (!hasEvalTimeoutProbes(previous) && hasEvalTimeoutProbes(current)) {
      pauseDetector.resume();
    }
  }

  @Override
  public void afterApply(Configuration previous, Configuration current) {
    // suspend once the removed probes are no longer instrumented
    if (hasEvalTimeoutProbes(previous) && !hasEvalTimeoutProbes(current)) {
      pauseDetector.suspend();
    }
  }

  /**
   * Returns whether the configuration has probes evaluating conditions or templates.
   */
  static boolean hasEvalTimeoutProbes(Configuration configuration) {
    if (configuration == null) {
      return false;
    }
    if (!configuration.getSpanDecorationProbes().isEmpty()
        || !configuration.getTriggerProbes().isEmpty()) {
      return true;
    }
    for (LogProbe logProbe : configuration.getLogProbes()) {
      // Exception Replay probes only evaluate a trivial condition, see class Javadoc
      if (!(logProbe instanceof ExceptionProbe)) {
        return true;
      }
    }
    return false;
  }
}
