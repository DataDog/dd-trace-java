package datadog.trace.api;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_AGENTLESS_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_AGENTLESS_URL;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_MODULE_NAME;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_RESOURCE_FOLDER_NAMES;
import static datadog.trace.api.config.CiVisibilityConfig.TEST_OPTIMIZATION_PAYLOADS_IN_FILES;
import static datadog.trace.api.config.CiVisibilityConfig.TEST_SESSION_NAME;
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

/** Tests that {@link Config} and {@link InstrumenterConfig} read the CI Visibility group. */
@ExtendWith(WithConfigExtension.class)
class ConfigCiVisibilityTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = CIVISIBILITY_ENABLED, value = "true")
  @WithConfig(key = CIVISIBILITY_AGENTLESS_URL, value = "https://agentless.example.com")
  @WithConfig(key = CIVISIBILITY_MODULE_NAME, value = "module")
  @WithConfig(key = TEST_SESSION_NAME, value = "session")
  @WithConfig(key = TEST_OPTIMIZATION_PAYLOADS_IN_FILES, value = "true")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(InstrumenterConfig.get().isCiVisibilityEnabled());
    assertTrue(config.isCiVisibilityEnabled());
    assertEquals("https://agentless.example.com", config.getCiVisibilityAgentlessUrl());
    assertEquals("module", config.getCiVisibilityModuleName());
    assertEquals("session", config.getCiVisibilitySessionName());
    assertTrue(config.isTestOptimizationPayloadsInFiles());
    assertEquals("citest", config.getAgentlessLogSubmissionProduct());
  }

  @Test
  void readsTheDefaults() {
    Config config = Config.get();

    assertFalse(InstrumenterConfig.get().isCiVisibilityEnabled());
    assertFalse(config.getCiVisibilityConfig().agentlessEnabled());
    assertNull(config.getCiVisibilityConfig().sessionName());
    assertEquals("apm", config.getAgentlessLogSubmissionProduct());
  }

  @Test
  void readsTheGroupFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(CIVISIBILITY_AGENTLESS_ENABLED, "true");
    properties.setProperty(CIVISIBILITY_RESOURCE_FOLDER_NAMES, "/res/");

    Config config = Config.get(properties);

    assertTrue(config.getCiVisibilityConfig().agentlessEnabled());
    assertEquals(asList("/res/"), config.getCiVisibilityConfig().resourceFolderNames());
    assertFalse(Config.get().getCiVisibilityConfig().agentlessEnabled());
  }
}
