package datadog.trace.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_AGENTLESS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_TAGS;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_UPLOAD_PERIOD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.profiling.ProfilingEnablement;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} delegate to the profiling group. */
@ExtendWith(WithConfigExtension.class)
class ConfigProfilingTest {
  @Test
  @WithConfig(key = PROFILING_ENABLED, value = "armed")
  @WithConfig(key = PROFILING_AGENTLESS, value = "true")
  @WithConfig(key = PROFILING_TAGS, value = "team:profiling")
  @WithConfig(key = PROFILING_UPLOAD_PERIOD, value = "20")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(config.isProfilingEnabled());
    assertEquals(ProfilingEnablement.ARMED, config.getProfilingEnablement());
    assertTrue(InstrumenterConfig.get().isProfilingEnabled());
    assertEquals(20, config.getProfilingUploadPeriod());
    assertEquals("profiling", config.getMergedProfilingTags().get("team"));
    assertEquals(
        "https://intake.profile.datadoghq.com/api/v2/profile", config.getFinalProfilingUrl());
  }

  @Test
  void readsSettingsFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(PROFILING_ENABLED, "true");
    properties.setProperty(PROFILING_TAGS, "team:profiling");
    Config config = Config.get(properties);

    assertTrue(config.isProfilingEnabled());
    assertEquals("profiling", config.getMergedProfilingTags().get("team"));
    assertFalse(Config.get().isProfilingEnabled());
    assertNull(Config.get().getMergedProfilingTags().get("team"));
  }
}
