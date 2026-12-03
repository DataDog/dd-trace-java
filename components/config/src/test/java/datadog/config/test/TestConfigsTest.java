package datadog.config.test;

import static datadog.config.internal.ConfigInternals.isBuildTime;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.sample.AIGuardConfig.AI_GUARD_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.RecordingDiagnostics;
import datadog.config.internal.Conversion;
import datadog.config.internal.KeySpec;
import datadog.config.sample.AIGuardConfig;
import org.junit.jupiter.api.Test;

class TestConfigsTest {
  private static final String PROPERTY = "dd.test.configs.site";
  private static final KeySpec<String> SITE =
      KeySpec.builder("DD_TEST_CONFIGS_SITE", Conversion.STRING).defaultValue("default").build();

  @Test
  void createsGroupFromValues() {
    AIGuardConfig config =
        TestConfigs.create(AI_GUARD_CONFIG_DESC, "DD_AI_GUARD_TIMEOUT", "5", "DD_SITE", "us5");

    assertEquals(5, config.timeout());
    assertEquals("https://app.us5/api/v2/ai-guard", config.endpoint());
  }

  @Test
  void refusesNameWithoutValue() {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> TestConfigs.create(AI_GUARD_CONFIG_DESC, "DD_AI_GUARD_TIMEOUT"));
    assertEquals("Expected names each followed by a value, got 1 strings", exception.getMessage());
  }

  @Test
  void buildsRuntimeConfigFromLastValueOfEachKey() {
    Config config =
        TestConfigs.builder()
            .set("DD_TEST_CONFIGS_SITE", "first")
            .set("DD_TEST_CONFIGS_SITE", "second")
            .build();

    assertFalse(isBuildTime(config));
    assertEquals("second", resolve(config, SITE));
  }

  @Test
  void reportsTelemetryAndDiagnosticsWhenAsked() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();
    RecordingDiagnostics diagnostics = new RecordingDiagnostics();
    Config config =
        TestConfigs.builder()
            .set("DD_TEST_CONFIGS_PORT", "x")
            .reporter(reporter)
            .diagnostics(diagnostics)
            .build();

    resolve(config, KeySpec.builder("DD_TEST_CONFIGS_PORT", Conversion.INTEGER).build());

    assertEquals(
        asList(
            "DD_TEST_CONFIGS_PORT 1 DEFAULT null",
            "DD_TEST_CONFIGS_PORT 2 CODE x",
            "DD_TEST_CONFIGS_PORT 3 DEFAULT null"),
        reporter.reports());
    assertEquals(
        singletonList("invalid DD_TEST_CONFIGS_PORT x CODE NumberFormatException"),
        diagnostics.events);
  }

  @Test
  void buildsBuildTimeConfig() {
    assertTrue(isBuildTime(TestConfigs.builder().buildTime().build()));
  }

  @Test
  void readsProcessSourcesOnlyWhenAsked() {
    KeySpec<String> path = KeySpec.builder("PATH", Conversion.STRING).build();
    String previous = System.setProperty(PROPERTY, "property");
    try {
      assertEquals("default", resolve(TestConfigs.builder().build(), SITE));
      assertNull(resolve(TestConfigs.builder().build(), path));
      Config config = TestConfigs.builder().withProcessSources().build();
      assertEquals("property", resolve(config, SITE));
      assertNotNull(resolve(config, path));
      Config overridden =
          TestConfigs.builder().set("DD_TEST_CONFIGS_SITE", "test").withProcessSources().build();
      assertEquals("test", resolve(overridden, SITE));
    } finally {
      if (previous == null) {
        System.clearProperty(PROPERTY);
      } else {
        System.setProperty(PROPERTY, previous);
      }
    }
  }
}
