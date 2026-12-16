package com.datadog.iast.sink;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.overhead.Operations;
import datadog.trace.api.iast.sink.WeakRandomnessModule;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class WeakRandomnessModuleTest extends IastModuleImplJavaTestBase {

  private WeakRandomnessModule module;

  @BeforeEach
  void setup() {
    module = new WeakRandomnessModuleImpl(dependencies);
  }

  @TableTest({
    "scenario     | evidence                   | secure",
    "Random       | java.util.Random           | false ",
    "SecureRandom | java.security.SecureRandom | true  "
  })
  void testWeakRandomnessDetection(Class<?> evidence, boolean secure) {
    // report is called with current active span
    when(tracer.activeSpan()).thenReturn(span);
    module.onWeakRandom(evidence);
    if (secure) {
      verifyNoInteractions(reporter);
    } else {
      verify(reporter).report(eq(span), any());
    }

    // report is called with a new span if no active span
    when(tracer.activeSpan()).thenReturn(null);
    module.onWeakRandom(evidence);
    if (secure) {
      verifyNoInteractions(reporter);
    } else {
      // one call with the active span above, one more with any span here
      verify(reporter, times(2)).report(any(), any());
    }
  }

  @Test
  void testNothingIsReportedIfNoQuotaAvailable() {
    when(overheadController.consumeQuota(
            eq(Operations.REPORT_VULNERABILITY), eq(span), any(VulnerabilityType.class)))
        .thenReturn(false);

    // when
    module.onWeakRandom(Random.class);

    // then: mirrors the Groovy original's `0 * _` on its reporter mock
    verifyNoInteractions(reporter);
  }
}
