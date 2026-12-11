package com.datadog.profiling.agent;

import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.datadog.profiling.remoteconfig.ProfilingConfigPoller;
import datadog.config.test.TestConfigs;
import datadog.trace.api.GlobalConfig;
import datadog.trace.api.profiling.ProfilingConfig;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class ProfilingAgentTest {
  /**
   * Profiling remote config only applies to armed profiling: otherwise, subscribing to it doesn't
   * wait for the lock that the profiler initialization holds, which would hold up the remote config
   * of every other product.
   */
  @Test
  void startRemoteConfigDoesNotWaitForTheProfilerInitializationUnlessArmed() {
    ProfilingConfig profiling = GlobalConfig.load(PROFILING_CONFIG_DESC);
    assumeFalse(ProfilingConfigPoller.isEnabled(profiling), "profiling is armed");

    // as if the profiler were being initialized
    synchronized (ProfilingAgent.class) {
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () ->
              ProfilingAgent.startRemoteConfig(
                  null, profiling, TestConfigs.create(DATADOG_PROFILER_CONFIG_DESC)));
    }
  }
}
