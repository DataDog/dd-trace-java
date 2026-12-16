package datadog.config.test;

import static datadog.config.sample.AIGuardConfig.AI_GUARD_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.config.Config;
import datadog.config.sample.AIGuardConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ConfigExtension.class)
@SetConfig(name = "DD_SITE", value = "datad0g.com")
@SetConfig(name = "DD_AI_GUARD_TIMEOUT", value = "5")
class ConfigExtensionTest {
  @Test
  void resolvesConfigFromClassValues(Config config) {
    AIGuardConfig aiGuard = config.load(AI_GUARD_CONFIG_DESC);

    assertEquals(5, aiGuard.timeout());
    assertEquals("https://app.datad0g.com/api/v2/ai-guard", aiGuard.endpoint());
  }

  @Test
  @SetConfig(name = "DD_AI_GUARD_TIMEOUT", value = "7")
  void replacesClassValuesWithMethodValues(Config config) {
    AIGuardConfig aiGuard = config.load(AI_GUARD_CONFIG_DESC);

    assertEquals(7, aiGuard.timeout());
    assertEquals("https://app.datad0g.com/api/v2/ai-guard", aiGuard.endpoint());
  }

  @Test
  void leavesOtherParametersToOtherResolvers(Config config, TestInfo info) {
    assertEquals(5, config.load(AI_GUARD_CONFIG_DESC).timeout());
    assertEquals("leavesOtherParametersToOtherResolvers(Config, TestInfo)", info.getDisplayName());
  }
}
