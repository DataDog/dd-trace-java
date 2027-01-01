package com.datadog.profiling.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public class ProfilerFlareReporterTest {
  private static final String DDPROF_KEY =
      ProfilingConfig.PROFILING_DATADOG_PROFILER_JMETHODID_OPTIM_ENABLED;
  private static final String ASYNC_KEY = "profiling.experimental.async.jmethodid_optim.enabled";

  private static Stream<Arguments> jmethodIDOptimSettings() {
    return Stream.of(
        Arguments.of(null, null, "unset"),
        Arguments.of("", null, "unset"),
        Arguments.of("true", null, "true"),
        Arguments.of("false", null, "false"),
        Arguments.of(null, "false", "false"),
        Arguments.of(null, "true", "true"),
        Arguments.of("true", "false", "true"),
        Arguments.of("false", "true", "false"));
  }

  @ParameterizedTest
  @MethodSource("jmethodIDOptimSettings")
  void reportsEffectiveJMethodIDOptimSetting(String ddprofValue, String asyncValue, String shown) {
    Properties props = new Properties();
    if (ddprofValue != null) {
      props.put(DDPROF_KEY, ddprofValue);
    }
    if (asyncValue != null) {
      props.put(ASYNC_KEY, asyncValue);
    }
    StringBuilder sb = new StringBuilder();
    ProfilerFlareReporter.appendJMethodIDOptim(sb, ConfigProvider.withPropertiesOverride(props));
    assertEquals(
        "DDProf jmethodID Optim Enabled: "
            + shown
            + " (default: unset (ddprof selects the mode))\n",
        sb.toString());
  }
}
