package datadog.trace.api;

import static datadog.trace.api.config.CrashTrackingConfig.CRASH_TRACKING_AGENTLESS;
import static datadog.trace.api.config.CrashTrackingConfig.CRASH_TRACKING_TAGS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the crash tracking config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigCrashTrackingTest {
  @Test
  @WithConfig(key = CRASH_TRACKING_AGENTLESS, value = "true")
  @WithConfig(key = CRASH_TRACKING_TAGS, value = "team:crash")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals("crash", config.getMergedCrashTrackingTags().get("team"));
    assertEquals(
        "https://instrumentation-telemetry-intake.datadoghq.com/api/v2/apmtelemetry",
        config.getFinalCrashTrackingTelemetryUrl());
    assertEquals(
        "https://error-tracking-intake.datadoghq.com/api/v2/errorsintake",
        config.getFinalCrashTrackingErrorTrackingUrl());
  }

  @Test
  void readsSettingsFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(CRASH_TRACKING_AGENTLESS, "true");
    properties.setProperty(CRASH_TRACKING_TAGS, "team:crash");
    Config config = Config.get(properties);

    assertEquals("crash", config.getMergedCrashTrackingTags().get("team"));
    assertEquals(
        "https://error-tracking-intake.datadoghq.com/api/v2/errorsintake",
        config.getFinalCrashTrackingErrorTrackingUrl());
    assertNull(Config.get().getMergedCrashTrackingTags().get("team"));
    assertEquals(
        "http://localhost:8126/evp_proxy/v4/api/v2/errorsintake",
        Config.get().getFinalCrashTrackingErrorTrackingUrl());
  }
}
