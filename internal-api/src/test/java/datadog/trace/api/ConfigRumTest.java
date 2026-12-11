package datadog.trace.api;

import static datadog.trace.api.config.RumConfig.RUM_APPLICATION_ID;
import static datadog.trace.api.config.RumConfig.RUM_CLIENT_TOKEN;
import static datadog.trace.api.config.RumConfig.RUM_DEFAULT_PRIVACY_LEVEL;
import static datadog.trace.api.config.RumConfig.RUM_ENABLED;
import static datadog.trace.api.config.RumConfig.RUM_MAJOR_VERSION;
import static datadog.trace.api.config.RumConfig.RUM_REMOTE_CONFIGURATION_ID;
import static datadog.trace.api.config.RumConfig.RUM_SESSION_REPLAY_SAMPLE_RATE;
import static datadog.trace.api.config.RumConfig.RUM_SESSION_SAMPLE_RATE;
import static datadog.trace.api.config.RumConfig.RUM_SITE;
import static datadog.trace.api.config.RumConfig.RUM_TRACK_RESOURCES;
import static datadog.trace.api.rum.RumInjectorConfig.PrivacyLevel.MASK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.rum.RumInjectorConfig;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} read the RUM config groups. */
@ExtendWith(WithConfigExtension.class)
class ConfigRumTest {
  @Test
  @WithConfig(key = RUM_APPLICATION_ID, value = "app-id")
  @WithConfig(key = RUM_CLIENT_TOKEN, value = "token")
  @WithConfig(key = RUM_REMOTE_CONFIGURATION_ID, value = "remote-id")
  void leavesTheInjectionUnconfiguredWhenDisabled() {
    assertFalse(InstrumenterConfig.get().isRumEnabled());
    assertNull(Config.get().getRumInjectorConfig());
  }

  @Test
  @WithConfig(key = RUM_ENABLED, value = "true")
  @WithConfig(key = RUM_APPLICATION_ID, value = "app-id")
  @WithConfig(key = RUM_CLIENT_TOKEN, value = "token")
  @WithConfig(key = RUM_SITE, value = "datadoghq.eu")
  @WithConfig(key = RUM_MAJOR_VERSION, value = "5")
  @WithConfig(key = RUM_TRACK_RESOURCES, value = "true")
  @WithConfig(key = RUM_DEFAULT_PRIVACY_LEVEL, value = "mask")
  @WithConfig(key = RUM_SESSION_SAMPLE_RATE, value = "50")
  @WithConfig(key = RUM_SESSION_REPLAY_SAMPLE_RATE, value = "10")
  void configuresTheInjectionFromTheGroups() {
    assertTrue(InstrumenterConfig.get().isRumEnabled());
    RumInjectorConfig config = Config.get().getRumInjectorConfig();

    assertNotNull(config);
    assertEquals("app-id", config.applicationId);
    assertEquals("token", config.clientToken);
    assertEquals("datadoghq.eu", config.site);
    assertEquals(5, config.majorVersion);
    assertTrue(config.trackResources);
    assertNull(config.trackUserInteractions);
    assertNull(config.trackLongTask);
    assertEquals(MASK, config.defaultPrivacyLevel);
    assertEquals(50f, config.sessionSampleRate);
    assertEquals(10f, config.sessionReplaySampleRate);
    assertNull(config.remoteConfigurationId);
  }

  @Test
  @WithConfig(key = RUM_ENABLED, value = "true")
  @WithConfig(key = RUM_APPLICATION_ID, value = "app-id")
  @WithConfig(key = RUM_CLIENT_TOKEN, value = "token")
  @WithConfig(key = RUM_REMOTE_CONFIGURATION_ID, value = "remote-id")
  @WithConfig(key = RUM_MAJOR_VERSION, value = "4")
  void disablesTheInjectionOnInvalidSettings() {
    assertTrue(InstrumenterConfig.get().isRumEnabled());
    assertNull(Config.get().getRumInjectorConfig());
  }

  @Test
  void readsTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(RUM_ENABLED, "true");
    properties.setProperty(RUM_APPLICATION_ID, "app-id");
    properties.setProperty(RUM_CLIENT_TOKEN, "token");
    properties.setProperty(RUM_REMOTE_CONFIGURATION_ID, "remote-id");

    RumInjectorConfig config = Config.get(properties).getRumInjectorConfig();

    assertNotNull(config);
    assertEquals("app-id", config.applicationId);
    assertEquals("remote-id", config.remoteConfigurationId);
    assertEquals(6, config.majorVersion);
    assertNull(Config.get().getRumInjectorConfig());
  }
}
