package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.API_KEY;
import static datadog.trace.api.config.LlmObsConfig.LLMOBS_AGENTLESS_ENABLED;
import static datadog.trace.api.config.LlmObsConfig.LLMOBS_ENABLED;
import static datadog.trace.api.config.LlmObsConfig.LLMOBS_ML_APP;
import static datadog.trace.api.config.LlmObsConfig.LLMOBS_SAMPLE_RATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} and {@link InstrumenterConfig} read the LLM Observability group. */
@ExtendWith(WithConfigExtension.class)
class ConfigLLMObsTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = LLMOBS_ENABLED, value = "true")
  @WithConfig(key = LLMOBS_ML_APP, value = "ml-app")
  @WithConfig(key = LLMOBS_SAMPLE_RATE, value = "0.5")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(InstrumenterConfig.get().isLlmObsEnabled());
    assertTrue(config.isLlmObsEnabled());
    assertEquals("ml-app", config.getLlmObsMlApp());
    assertEquals(0.5, config.getLlmObsSampleRate());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsAgentlessModeFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(LLMOBS_ENABLED, "true");
    properties.setProperty(LLMOBS_AGENTLESS_ENABLED, "true");
    properties.setProperty(API_KEY, "123456789");

    Config config = Config.get(properties);

    assertTrue(config.isLlmObsAgentlessEnabled());
    assertTrue(config.getLlmObsConfig().agentlessEnabled());
    assertEquals("https://llmobs-intake.datadoghq.com/api/v2/llmobs", config.getFinalLLMObsUrl());
    assertFalse(Config.get().isLlmObsAgentlessEnabled());
  }

  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = "service", value = "my-service")
  void defaultsTheMlAppToTheService() {
    Config config = Config.get();

    assertFalse(InstrumenterConfig.get().isLlmObsEnabled());
    assertEquals("my-service", config.getLlmObsMlApp());
    assertFalse(config.isLlmObsAgentlessEnabled());
    assertEquals(1.0, config.getLlmObsSampleRate());
  }
}
