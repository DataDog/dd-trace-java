package datadog.trace.api;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_DEBUG_PORT;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_GRADLE_SOURCE_SETS;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_JACOCO_PLUGIN_VERSION;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_SIGNAL_SERVER_PORT;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} reads the CI Visibility build system group. */
@ExtendWith(WithConfigExtension.class)
class ConfigCiVisibilityBuildTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = CIVISIBILITY_JACOCO_PLUGIN_VERSION, value = "0.8.11")
  @WithConfig(key = CIVISIBILITY_GRADLE_SOURCE_SETS, value = "main,integration")
  @WithConfig(key = CIVISIBILITY_DEBUG_PORT, value = "5005")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals("0.8.11", config.getCiVisibilityJacocoPluginVersion());
    assertTrue(config.isCiVisibilityJacocoPluginVersionProvided());
    assertEquals(asList("main", "integration"), config.getCiVisibilityJacocoGradleSourceSets());
    assertEquals(Integer.valueOf(5005), config.getCiVisibilityDebugPort());
  }

  @Test
  void readsTheDefaults() {
    Config config = Config.get();

    assertTrue(config.getCiVisibilityBuildConfig().buildInstrumentationEnabled());
    assertEquals("0.8.16", config.getCiVisibilityBuildConfig().jacocoPluginVersion());
    assertFalse(config.getCiVisibilityBuildConfig().jacocoPluginVersionProvided());
    assertNull(config.getCiVisibilityBuildConfig().debugPort());
  }

  @Test
  void readsTheGroupFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(CIVISIBILITY_SIGNAL_SERVER_PORT, "1234");

    Config config = Config.get(properties);

    assertEquals(1234, config.getCiVisibilityBuildConfig().signalServerPort());
    assertEquals(0, Config.get().getCiVisibilityBuildConfig().signalServerPort());
  }
}
