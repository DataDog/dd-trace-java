package datadog.trace.api.appsec;

import static datadog.trace.api.appsec.ScaConfig.SCA_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ScaConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    ScaConfig config = TestConfigs.create(SCA_CONFIG_DESC);

    assertNull(config.configuredEnabled());
    assertFalse(config.enabled());
    assertEquals(1000, config.maxTrackedDependencies());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(SCA_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_APPSEC_SCA_ENABLED 1 DEFAULT null",
            "DD_APPSEC_SCA_MAX_TRACKED_DEPENDENCIES 1 DEFAULT 1000"),
        reporter.reports());
  }

  @TableTest({
    "scenario | enabled | configured | expected",
    "unset    |         |            | false   ",
    "true     | true    | true       | true    ",
    "false    | false   | false      | false   "
  })
  void readsTheSwitch(@Nullable String enabled, @Nullable Boolean configured, boolean expected) {
    ScaConfig config = TestConfigs.create(SCA_CONFIG_DESC, "DD_APPSEC_SCA_ENABLED", enabled);

    assertEquals(configured, config.configuredEnabled());
    assertEquals(expected, config.enabled());
  }

  @Test
  void readsTheTrackingLimit() {
    ScaConfig config =
        TestConfigs.create(SCA_CONFIG_DESC, "DD_APPSEC_SCA_MAX_TRACKED_DEPENDENCIES", "5");

    assertEquals(5, config.maxTrackedDependencies());
  }
}
