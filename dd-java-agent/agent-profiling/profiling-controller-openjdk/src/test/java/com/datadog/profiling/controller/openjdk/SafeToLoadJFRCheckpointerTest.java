package com.datadog.profiling.controller.openjdk;

import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.datadog.profiling.utils.ExcludedVersions;
import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

public class SafeToLoadJFRCheckpointerTest {

  @Test
  public void testSafeToLoad() {
    Assumptions.assumeTrue(ExcludedVersions.isVersionExcluded());
    assertThrows(
        IllegalArgumentException.class,
        () -> new JFREventContextIntegration(TestConfigs.create(PROFILING_CONFIG_DESC)));
  }
}
