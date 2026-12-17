package com.datadog.debugger.agent;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.datadog.debugger.probe.ExceptionProbe;
import com.datadog.debugger.probe.LogProbe;
import com.datadog.debugger.probe.MetricProbe;
import com.datadog.debugger.probe.ProbeDefinition;
import com.datadog.debugger.probe.SpanDecorationProbe;
import com.datadog.debugger.probe.TriggerProbe;
import com.datadog.debugger.probe.Where;
import datadog.trace.bootstrap.debugger.ProbeId;
import datadog.trace.bootstrap.debugger.util.PauseDetector;
import java.util.List;
import org.junit.jupiter.api.Test;

public class PauseDetectorProbeListenerTest {
  private static final ProbeId PROBE_ID = new ProbeId("beae1807-f3b0-4ea8-a74f-826790c5e6f8", 0);
  private static final ProbeId PROBE_ID2 = new ProbeId("beae1808-f3b0-4ea8-a74f-826790c5e6f8", 0);

  private final PauseDetector pauseDetector = mock(PauseDetector.class);
  private final PauseDetectorProbeListener listener = new PauseDetectorProbeListener(pauseDetector);

  @Test
  public void resumesBeforeFirstTimeoutProbe() {
    Configuration withLogProbe = configuration(singletonList(logProbe(PROBE_ID)));
    listener.beforeApply(null, withLogProbe);
    verify(pauseDetector).resume();
    listener.afterApply(null, withLogProbe);
    verify(pauseDetector, never()).suspend();
  }

  @Test
  public void suspendsAfterLastTimeoutProbe() {
    Configuration withLogProbe = configuration(singletonList(logProbe(PROBE_ID)));
    Configuration empty = configuration(emptyList());
    listener.beforeApply(withLogProbe, empty);
    verifyNoInteractions(pauseDetector);
    listener.afterApply(withLogProbe, empty);
    verify(pauseDetector).suspend();
  }

  @Test
  public void noTransitionWhileTimeoutProbesRemain() {
    Configuration oneLogProbe = configuration(singletonList(logProbe(PROBE_ID)));
    Configuration twoLogProbes = configuration(asList(logProbe(PROBE_ID), logProbe(PROBE_ID2)));
    Configuration spanDecorationOnly = configuration(singletonList(spanDecorationProbe()));
    apply(oneLogProbe, twoLogProbes);
    // log probes removed, span decoration probe remains
    apply(twoLogProbes, spanDecorationOnly);
    verifyNoInteractions(pauseDetector);
  }

  @Test
  public void hasTimeoutProbes() {
    assertFalse(PauseDetectorProbeListener.hasEvalTimeoutProbes(null));
    assertFalse(PauseDetectorProbeListener.hasEvalTimeoutProbes(configuration(emptyList())));
    assertTrue(
        PauseDetectorProbeListener.hasEvalTimeoutProbes(
            configuration(singletonList(logProbe(PROBE_ID)))));
    assertTrue(
        PauseDetectorProbeListener.hasEvalTimeoutProbes(
            configuration(singletonList(spanDecorationProbe()))));
    assertTrue(
        PauseDetectorProbeListener.hasEvalTimeoutProbes(
            configuration(
                singletonList(
                    TriggerProbe.builder()
                        .probeId(PROBE_ID)
                        .where("java.lang.String", "concat")
                        .build()))));
    // no condition or template evaluated under a timeout
    assertFalse(
        PauseDetectorProbeListener.hasEvalTimeoutProbes(
            configuration(
                singletonList(
                    MetricProbe.builder()
                        .probeId(PROBE_ID)
                        .where("java.lang.String", "concat")
                        .build()))));
    assertFalse(
        PauseDetectorProbeListener.hasEvalTimeoutProbes(
            configuration(singletonList(exceptionProbe()))));
    assertTrue(
        PauseDetectorProbeListener.hasEvalTimeoutProbes(
            configuration(asList(exceptionProbe(), logProbe(PROBE_ID2)))));
  }

  private void apply(Configuration previous, Configuration current) {
    listener.beforeApply(previous, current);
    listener.afterApply(previous, current);
  }

  private static Configuration configuration(List<? extends ProbeDefinition> probes) {
    return Configuration.builder().add(probes).build();
  }

  private static LogProbe logProbe(ProbeId probeId) {
    return LogProbe.builder().probeId(probeId).where("java.lang.String", "concat").build();
  }

  private static SpanDecorationProbe spanDecorationProbe() {
    return SpanDecorationProbe.builder()
        .probeId(PROBE_ID2)
        .where("java.lang.String", "concat")
        .build();
  }

  private static ExceptionProbe exceptionProbe() {
    return new ExceptionProbe(
        PROBE_ID, Where.of("java.lang.String", "concat", null), null, null, null, 0);
  }
}
