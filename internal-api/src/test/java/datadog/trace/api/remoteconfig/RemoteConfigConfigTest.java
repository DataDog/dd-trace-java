package datadog.trace.api.remoteconfig;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.remoteconfig.RemoteConfigConfig.REMOTE_CONFIG_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class RemoteConfigConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    RemoteConfigConfig config = TestConfigs.create(REMOTE_CONFIG_CONFIG_DESC);

    assertTrue(config.enabled());
    assertFalse(config.integrityCheckEnabled());
    assertNull(config.url());
    assertEquals(5f, config.pollIntervalSeconds());
    assertEquals(5120, config.maxPayloadSize());
    assertEquals(5120 * 1024L, config.maxPayloadSizeBytes());
    assertEquals(
        "5c4ece41241a1bb513f6e3e5df74ab7d5183dfffbd71bfd43127920d880569fd", config.targetsKeyId());
    assertEquals(
        "e3f1f98c9da02a93bb547f448b472d727e14b22455235796fe49863856252508", config.targetsKey());
    assertEquals(64, config.maxExtraServices());
  }

  @Test
  void readsConfiguredValues() {
    RemoteConfigConfig config =
        TestConfigs.builder()
            .set("DD_REMOTE_CONFIGURATION_ENABLED", "false")
            .set("DD_REMOTE_CONFIG_INTEGRITY_CHECK_ENABLED", "true")
            .set("DD_REMOTE_CONFIG_URL", "http://localhost:8126/v0.7/config")
            .set("DD_REMOTE_CONFIG_POLL_INTERVAL_SECONDS", "0.5")
            .set("DD_REMOTE_CONFIG_MAX_PAYLOAD_SIZE", "2")
            .set("DD_RC_TARGETS_KEY_ID", "key-id")
            .set("DD_RC_TARGETS_KEY", "abcdef")
            .set("DD_REMOTE_CONFIG_MAX_EXTRA_SERVICES", "8")
            .build()
            .load(REMOTE_CONFIG_CONFIG_DESC);

    assertFalse(config.enabled());
    assertTrue(config.integrityCheckEnabled());
    assertEquals("http://localhost:8126/v0.7/config", config.url());
    assertEquals(0.5f, config.pollIntervalSeconds());
    assertEquals(2, config.maxPayloadSize());
    assertEquals(2048L, config.maxPayloadSizeBytes());
    assertEquals("key-id", config.targetsKeyId());
    assertEquals("abcdef", config.targetsKey());
    assertEquals(8, config.maxExtraServices());
  }

  @TableTest({
    "scenario             | enabled | legacyEnabled | expected",
    "default              |         |               | true    ",
    "key                  | false   |               | false   ",
    "legacy key           |         | false         | false   ",
    "key wins over legacy | true    | false         | true    ",
    "invalid key skipped  | maybe   | false         | true    "
  })
  void readsTheDeprecatedSwitch(
      @Nullable String enabled, @Nullable String legacyEnabled, boolean expected) {
    RemoteConfigConfig config =
        TestConfigs.create(
            REMOTE_CONFIG_CONFIG_DESC,
            "DD_REMOTE_CONFIGURATION_ENABLED",
            enabled,
            "DD_REMOTE_CONFIG_ENABLED",
            legacyEnabled);

    assertEquals(expected, config.enabled());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    RemoteConfigConfig config =
        TestConfigs.builder().buildTime().build().load(REMOTE_CONFIG_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "RemoteConfigConfig.configuredEnabled()",
        "DD_REMOTE_CONFIGURATION_ENABLED",
        config::enabled);
    assertRuntimeKeyAtBuildTime(
        "RemoteConfigConfig.maxExtraServices()",
        "DD_REMOTE_CONFIG_MAX_EXTRA_SERVICES",
        config::maxExtraServices);
  }
}
