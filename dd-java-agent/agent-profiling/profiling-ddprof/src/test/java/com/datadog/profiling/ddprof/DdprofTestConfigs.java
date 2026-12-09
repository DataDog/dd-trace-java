package com.datadog.profiling.ddprof;

import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;

import datadog.config.test.TestConfigs;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import java.util.Locale;
import java.util.Properties;

/** Creates the Datadog profiler settings of the properties that tests pass to a provider. */
final class DdprofTestConfigs {
  private DdprofTestConfigs() {}

  /**
   * Creates the Datadog profiler settings of properties keyed by property name.
   *
   * @param properties the properties, such as {@code profiling.ddprof.cpu.enabled}
   * @return the settings
   */
  static DatadogProfilerConfig ddprof(Properties properties) {
    TestConfigs.Builder builder = TestConfigs.builder();
    for (String name : properties.stringPropertyNames()) {
      builder.set(
          "DD_" + name.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT),
          properties.getProperty(name));
    }
    return builder.build().load(DATADOG_PROFILER_CONFIG_DESC);
  }
}
