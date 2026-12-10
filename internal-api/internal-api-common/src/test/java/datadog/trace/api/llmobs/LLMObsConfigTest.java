package datadog.trace.api.llmobs;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.llmobs.LLMObsConfig.LLM_OBS_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class LLMObsConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    LLMObsConfig config = TestConfigs.create(LLM_OBS_CONFIG_DESC);

    assertFalse(config.enabled());
    assertEquals("service", config.mlApp("service"));
    assertFalse(config.agentlessEnabled());
    assertEquals(1.0, config.sampleRate());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(LLM_OBS_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_LLMOBS_ENABLED 1 DEFAULT false",
            "DD_LLMOBS_ML_APP 1 DEFAULT null",
            "DD_LLMOBS_AGENTLESS_ENABLED 1 DEFAULT false",
            "DD_LLMOBS_SAMPLE_RATE 1 DEFAULT 1.0"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    LLMObsConfig config =
        TestConfigs.builder()
            .set("DD_LLMOBS_ENABLED", "true")
            .set("DD_LLMOBS_ML_APP", "ml-app")
            .set("DD_LLMOBS_AGENTLESS_ENABLED", "true")
            .set("DD_LLMOBS_SAMPLE_RATE", "0.25")
            .build()
            .load(LLM_OBS_CONFIG_DESC);

    assertTrue(config.enabled());
    assertEquals("ml-app", config.mlApp("service"));
    assertTrue(config.agentlessEnabled());
    assertEquals(0.25, config.sampleRate());
  }

  @TableTest({
    "scenario     | mlApp  | expected",
    "unset        |        | service ",
    "empty        | ''     | service ",
    "configured   | ml-app | ml-app  ",
    "blank is set | ' '    | ' '     "
  })
  void defaultsTheMlAppToTheService(@Nullable String mlApp, String expected) {
    LLMObsConfig config = TestConfigs.create(LLM_OBS_CONFIG_DESC, "DD_LLMOBS_ML_APP", mlApp);

    assertEquals(expected, config.mlApp("service"));
  }

  @TableTest({
    "scenario           | rate  | expected",
    "zero               | 0.0   | 0.0     ",
    "one                | 1     | 1.0     ",
    "fraction           | 0.5   | 0.5     ",
    "negative           | -0.1  | 1.0     ",
    "above one          | 1.5   | 1.0     ",
    "invalid is skipped | maybe | 1.0     "
  })
  void fallsBackToSamplingEverything(String rate, double expected) {
    LLMObsConfig config = TestConfigs.create(LLM_OBS_CONFIG_DESC, "DD_LLMOBS_SAMPLE_RATE", rate);

    assertEquals(expected, config.sampleRate());
  }

  @Test
  void readsTheProductSwitchFromABuildTimeConfig() {
    LLMObsConfig config =
        TestConfigs.builder()
            .set("DD_LLMOBS_ENABLED", "true")
            .buildTime()
            .build()
            .load(LLM_OBS_CONFIG_DESC);

    assertTrue(config.enabled());
    assertRuntimeKeyAtBuildTime(
        "LLMObsConfig.configuredMlApp()", "DD_LLMOBS_ML_APP", () -> config.mlApp("service"));
    assertRuntimeKeyAtBuildTime(
        "LLMObsConfig.agentlessEnabled()", "DD_LLMOBS_AGENTLESS_ENABLED", config::agentlessEnabled);
    assertRuntimeKeyAtBuildTime(
        "LLMObsConfig.configuredSampleRate()", "DD_LLMOBS_SAMPLE_RATE", config::sampleRate);
  }
}
