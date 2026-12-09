package datadog.trace.api;

import static datadog.trace.api.config.RemoteConfigConfig.REMOTE_CONFIGURATION_ENABLED;
import static datadog.trace.api.config.RemoteConfigConfig.REMOTE_CONFIG_INTEGRITY_CHECK_ENABLED;
import static datadog.trace.api.config.RemoteConfigConfig.REMOTE_CONFIG_MAX_EXTRA_SERVICES;
import static datadog.trace.api.config.RemoteConfigConfig.REMOTE_CONFIG_TARGETS_KEY;
import static datadog.trace.api.config.RemoteConfigConfig.REMOTE_CONFIG_TARGETS_KEY_ID;
import static datadog.trace.api.config.RemoteConfigConfig.REMOTE_CONFIG_URL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.remoteconfig.RemoteConfigConfig;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the Remote Configuration config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigRemoteConfigTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = REMOTE_CONFIG_INTEGRITY_CHECK_ENABLED, value = "true")
  @WithConfig(key = REMOTE_CONFIG_TARGETS_KEY_ID, value = "key-id")
  @WithConfig(key = REMOTE_CONFIG_TARGETS_KEY, value = "abcdef")
  @WithConfig(key = REMOTE_CONFIG_MAX_EXTRA_SERVICES, value = "8")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(config.isRemoteConfigIntegrityCheckEnabled());
    assertEquals("key-id", config.getRemoteConfigTargetsKeyId());
    assertEquals("abcdef", config.getRemoteConfigTargetsKey());
    assertEquals(8, config.getRemoteConfigMaxExtraServices());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(REMOTE_CONFIGURATION_ENABLED, "false");
    properties.setProperty(REMOTE_CONFIG_URL, "http://localhost:1234/config");

    RemoteConfigConfig remoteConfig = Config.get(properties).getRemoteConfigConfig();

    assertFalse(remoteConfig.enabled());
    assertEquals("http://localhost:1234/config", remoteConfig.url());
  }
}
