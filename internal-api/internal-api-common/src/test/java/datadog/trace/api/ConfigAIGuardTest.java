package datadog.trace.api;

import static datadog.trace.api.config.AIGuardConfig.AI_GUARD_ENABLED;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the AI Guard config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigAIGuardTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = AI_GUARD_ENABLED, value = "true")
  void readsEnabledFromTheGroup() {
    assertTrue(Config.get().isAiGuardEnabled());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsEnabledFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(AI_GUARD_ENABLED, "true");

    assertTrue(Config.get(properties).isAiGuardEnabled());
    assertFalse(Config.get().isAiGuardEnabled());
  }
}
