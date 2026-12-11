package datadog.trace.api.rum;

import static datadog.trace.api.rum.RumConfig.RUM_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;

class RumConfigTest {
  @Test
  void isDisabledByDefault() {
    RumConfig config = TestConfigs.create(RUM_CONFIG_DESC);

    assertFalse(config.enabled());
  }

  @Test
  void readsTheActivation() {
    RumConfig config = TestConfigs.create(RUM_CONFIG_DESC, "DD_RUM_ENABLED", "true");

    assertTrue(config.enabled());
  }

  @Test
  void holdsTheActivationAsBuildTimeSetting() {
    RumConfig config =
        TestConfigs.builder()
            .set("DD_RUM_ENABLED", "true")
            .buildTime()
            .build()
            .load(RUM_CONFIG_DESC);

    assertTrue(config.enabled());
  }
}
