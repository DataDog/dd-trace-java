package datadog.trace.api.crashtracking;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.crashtracking.CrashTrackingConfig.CRASH_TRACKING_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.ConfigOrigin;
import datadog.config.source.MapConfigSource;
import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CrashTrackingConfigTest {
  @Test
  void readsDeclaredDefaults() {
    CrashTrackingConfig config = TestConfigs.create(CRASH_TRACKING_CONFIG_DESC);

    assertTrue(config.enabled());
    assertFalse(config.agentless());
    assertEquals(emptyMap(), config.tags());
    assertTrue(config.errorsIntakeEnabled());
    assertFalse(config.extendedInfoEnabled());
    assertFalse(config.startForceFirst());
    assertNull(config.configuredAutoconfigEnabled());
    assertEquals(2, config.uploadTimeout());
    assertNull(config.proxyHost());
    assertNull(config.proxyPort());
    assertNull(config.proxyUsername());
    assertNull(config.proxyPassword());
  }

  @Test
  void readsConfiguredValues() {
    CrashTrackingConfig config =
        TestConfigs.builder()
            .set("DD_CRASHTRACKING_ENABLED", "false")
            .set("DD_CRASHTRACKING_AGENTLESS", "true")
            .set("DD_CRASHTRACKING_TAGS", "team:crash")
            .set("DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED", "false")
            .set("DD_CRASHTRACKING_EXTENDED_INFO_ENABLED", "true")
            .set("DD_CRASHTRACKING_DEBUG_START_FORCE_FIRST", "true")
            .set("DD_CRASHTRACKING_DEBUG_AUTOCONFIG_ENABLE", "true")
            .set("DD_CRASHTRACKING_UPLOAD_TIMEOUT", "5")
            .set("DD_CRASHTRACKING_PROXY_HOST", "proxy.example")
            .set("DD_CRASHTRACKING_PROXY_PORT", "3128")
            .set("DD_CRASHTRACKING_PROXY_USERNAME", "user")
            .set("DD_CRASHTRACKING_PROXY_PASSWORD", "secret")
            .build()
            .load(CRASH_TRACKING_CONFIG_DESC);

    assertFalse(config.enabled());
    assertTrue(config.agentless());
    assertEquals(singleTag("team", "crash"), config.tags());
    assertFalse(config.errorsIntakeEnabled());
    assertTrue(config.extendedInfoEnabled());
    assertTrue(config.startForceFirst());
    assertTrue(config.autoconfigEnabled(false));
    assertEquals(5, config.uploadTimeout());
    assertEquals("proxy.example", config.proxyHost());
    assertEquals(3128, config.proxyPort());
    assertEquals("user", config.proxyUsername());
    assertEquals("secret", config.proxyPassword());
    assertEquals(
        "CrashTrackingConfig{DD_CRASHTRACKING_ENABLED=false, DD_CRASHTRACKING_AGENTLESS=true, "
            + "DD_CRASHTRACKING_TAGS={team=crash}, DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED=false, "
            + "DD_CRASHTRACKING_EXTENDED_INFO_ENABLED=true, "
            + "DD_CRASHTRACKING_DEBUG_START_FORCE_FIRST=true, "
            + "DD_CRASHTRACKING_DEBUG_AUTOCONFIG_ENABLE=true, DD_CRASHTRACKING_UPLOAD_TIMEOUT=5, "
            + "DD_CRASHTRACKING_PROXY_HOST=proxy.example, DD_CRASHTRACKING_PROXY_PORT=3128, "
            + "DD_CRASHTRACKING_PROXY_USERNAME=user, DD_CRASHTRACKING_PROXY_PASSWORD=****}",
        config.toString());
  }

  @TableTest({
    "scenario      | value   | profilingEnabled | expected",
    "unset         |         | false            | false   ",
    "unset follows |         | true             | true    ",
    "enabled       | true    | false            | true    ",
    "disabled      | false   | true             | false   ",
    "invalid       | invalid | true             | true    "
  })
  void derivesAutoconfig(@Nullable String value, boolean profilingEnabled, boolean expected) {
    CrashTrackingConfig config =
        TestConfigs.create(
            CRASH_TRACKING_CONFIG_DESC, "DD_CRASHTRACKING_DEBUG_AUTOCONFIG_ENABLE", value);

    assertEquals(expected, config.autoconfigEnabled(profilingEnabled));
  }

  @TableTest({
    "scenario | value | expected",
    "unset    |       |         ",
    "port     | 3128  | 3128    ",
    "blank    | ' '   |         ",
    "invalid  | port  |         "
  })
  void parsesProxyPort(@Nullable String value, @Nullable Integer expected) {
    CrashTrackingConfig config =
        TestConfigs.create(CRASH_TRACKING_CONFIG_DESC, "DD_CRASHTRACKING_PROXY_PORT", value);

    assertEquals(expected, config.proxyPort());
  }

  @Test
  void mergesTagsFromEverySource() {
    Config config =
        Config.builder()
            .sources(
                source(ConfigOrigin.JVM_PROP, "team:crash"),
                source(ConfigOrigin.ENV, "team:env,region:eu"))
            .build();

    Map<String, String> expected = new HashMap<>();
    expected.put("team", "crash");
    expected.put("region", "eu");
    assertEquals(expected, config.load(CRASH_TRACKING_CONFIG_DESC).tags());
  }

  @Test
  void resolvesAndReportsEachKeyOnce() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();
    Config config =
        TestConfigs.builder()
            .set("DD_CRASHTRACKING_AGENTLESS", "true")
            .set("DD_CRASHTRACKING_PROXY_PASSWORD", "secret")
            .reporter(reporter)
            .build();

    CrashTrackingConfigDescriptor.INSTANCE.create(config);
    CrashTrackingConfigDescriptor.INSTANCE.create(config);

    assertEquals(
        asList(
            "DD_CRASHTRACKING_ENABLED 1 DEFAULT true",
            "DD_CRASHTRACKING_AGENTLESS 1 DEFAULT false",
            "DD_CRASHTRACKING_AGENTLESS 2 CODE true",
            "DD_CRASHTRACKING_AGENTLESS 3 CODE true",
            "DD_CRASHTRACKING_TAGS 1 DEFAULT {}",
            "DD_CRASHTRACKING_ERRORS_INTAKE_ENABLED 1 DEFAULT true",
            "DD_CRASHTRACKING_EXTENDED_INFO_ENABLED 1 DEFAULT false",
            "DD_CRASHTRACKING_DEBUG_START_FORCE_FIRST 1 DEFAULT false",
            "DD_CRASHTRACKING_DEBUG_AUTOCONFIG_ENABLE 1 DEFAULT null",
            "DD_CRASHTRACKING_UPLOAD_TIMEOUT 1 DEFAULT 2",
            "DD_CRASHTRACKING_PROXY_HOST 1 DEFAULT null",
            "DD_CRASHTRACKING_PROXY_PORT 1 DEFAULT null",
            "DD_CRASHTRACKING_PROXY_USERNAME 1 DEFAULT null",
            "DD_CRASHTRACKING_PROXY_PASSWORD 1 DEFAULT null sensitive",
            "DD_CRASHTRACKING_PROXY_PASSWORD 2 CODE secret sensitive",
            "DD_CRASHTRACKING_PROXY_PASSWORD 3 CODE secret sensitive"),
        reporter.reports());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    CrashTrackingConfig config =
        TestConfigs.builder()
            .set("DD_CRASHTRACKING_AGENTLESS", "true")
            .buildTime()
            .build()
            .load(CRASH_TRACKING_CONFIG_DESC);

    assertEquals("CrashTrackingConfig{}", config.toString());
    assertRuntimeKeyAtBuildTime(
        "CrashTrackingConfig.enabled()", "DD_CRASHTRACKING_ENABLED", config::enabled);
    assertRuntimeKeyAtBuildTime(
        "CrashTrackingConfig.agentless()", "DD_CRASHTRACKING_AGENTLESS", config::agentless);
    assertRuntimeKeyAtBuildTime(
        "CrashTrackingConfig.configuredTags()", "DD_CRASHTRACKING_TAGS", config::tags);
    assertRuntimeKeyAtBuildTime(
        "CrashTrackingConfig.uploadTimeout()",
        "DD_CRASHTRACKING_UPLOAD_TIMEOUT",
        config::uploadTimeout);
  }

  private static Map<String, String> singleTag(String key, String value) {
    Map<String, String> tags = new HashMap<>();
    tags.put(key, value);
    return tags;
  }

  private static MapConfigSource source(ConfigOrigin origin, String tags) {
    Map<String, String> values = new HashMap<>();
    values.put("DD_CRASHTRACKING_TAGS", tags);
    return new MapConfigSource(values, origin);
  }
}
