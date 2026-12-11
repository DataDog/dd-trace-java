package datadog.trace.api.rum;

import static datadog.trace.api.rum.RumInjectorConfig.PrivacyLevel.ALLOW;
import static datadog.trace.api.rum.RumInjectorConfig.PrivacyLevel.MASK;
import static datadog.trace.api.rum.RumSdkConfig.RUM_SDK_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;

class RumSdkConfigTest {
  @Test
  void leavesTheSettingsUnsetByDefault() {
    RumSdkConfig config = TestConfigs.create(RUM_SDK_CONFIG_DESC);

    assertNull(config.applicationId());
    assertNull(config.clientToken());
    assertNull(config.site());
    assertNull(config.service());
    assertNull(config.environment());
    assertEquals(6, config.majorVersion());
    assertNull(config.version());
    assertNull(config.trackUserInteractions());
    assertNull(config.trackResources());
    assertNull(config.trackLongTasks());
    assertNull(config.defaultPrivacyLevel());
    assertNull(config.sessionSampleRate());
    assertNull(config.sessionReplaySampleRate());
    assertNull(config.remoteConfigurationId());
  }

  @Test
  void readsConfiguredValues() {
    RumSdkConfig config =
        TestConfigs.builder()
            .set("DD_RUM_APPLICATION_ID", "app-id")
            .set("DD_RUM_CLIENT_TOKEN", "token")
            .set("DD_RUM_SITE", "datadoghq.eu")
            .set("DD_RUM_SERVICE", "my-service")
            .set("DD_RUM_ENVIRONMENT", "staging")
            .set("DD_RUM_MAJOR_VERSION", "5")
            .set("DD_RUM_VERSION", "1.2.3")
            .set("DD_RUM_TRACK_USER_INTERACTION", "true")
            .set("DD_RUM_TRACK_RESOURCES", "false")
            .set("DD_RUM_TRACK_LONG_TASKS", "true")
            .set("DD_RUM_DEFAULT_PRIVACY_LEVEL", "mask")
            .set("DD_RUM_SESSION_SAMPLE_RATE", "50.5")
            .set("DD_RUM_SESSION_REPLAY_SAMPLE_RATE", "10")
            .set("DD_RUM_REMOTE_CONFIGURATION_ID", "remote-id")
            .build()
            .load(RUM_SDK_CONFIG_DESC);

    assertEquals("app-id", config.applicationId());
    assertEquals("token", config.clientToken());
    assertEquals("datadoghq.eu", config.site());
    assertEquals("my-service", config.service());
    assertEquals("staging", config.environment());
    assertEquals(5, config.majorVersion());
    assertEquals("1.2.3", config.version());
    assertTrue(config.trackUserInteractions());
    assertFalse(config.trackResources());
    assertTrue(config.trackLongTasks());
    assertEquals(MASK, config.defaultPrivacyLevel());
    assertEquals(50.5f, config.sessionSampleRate());
    assertEquals(10f, config.sessionReplaySampleRate());
    assertEquals("remote-id", config.remoteConfigurationId());
  }

  @Test
  void readsThePrivacyLevelInAnyCase() {
    RumSdkConfig config =
        TestConfigs.create(RUM_SDK_CONFIG_DESC, "DD_RUM_DEFAULT_PRIVACY_LEVEL", "Allow");

    assertEquals(ALLOW, config.defaultPrivacyLevel());
  }

  @Test
  void skipsThePrivacyLevelSpelledInJson() {
    RumSdkConfig config =
        TestConfigs.create(RUM_SDK_CONFIG_DESC, "DD_RUM_DEFAULT_PRIVACY_LEVEL", "mask-user-input");

    assertNull(config.defaultPrivacyLevel());
  }

  @Test
  void skipsAnInvalidSampleRate() {
    RumSdkConfig config =
        TestConfigs.create(RUM_SDK_CONFIG_DESC, "DD_RUM_SESSION_SAMPLE_RATE", "invalid");

    assertNull(config.sessionSampleRate());
  }
}
