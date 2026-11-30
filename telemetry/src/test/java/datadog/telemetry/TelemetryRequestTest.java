package datadog.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.profiling.ProfilingEnablement;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TelemetryRequestTest {
  /**
   * An armed profiler is idle until remote config starts it, which it then reports as a product
   * change, so the application starts with it reported disabled.
   */
  @ParameterizedTest(name = "profiling enabled {0}, enablement {1} -> {2}")
  @CsvSource({
    "true,  ENABLED,  true",
    "true,  AUTO,     true",
    "true,  INJECTED, true",
    "true,  ARMED,    false",
    "false, DISABLED, false"
  })
  void armedProfilerIsReportedDisabledAtStartup(
      boolean profilingEnabled, ProfilingEnablement enablement, boolean expected) {
    assertEquals(
        expected, TelemetryRequest.isProfilerEnabledAtStartup(profilingEnabled, enablement));
  }
}
