package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.SITE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the intake config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigIntakeTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = SITE, value = "datad0g.com")
  @WithConfig(key = "API_KEY", value = "api-key", env = true)
  @WithConfig(key = "APP_KEY", value = "app-key", env = true)
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals("datad0g.com", config.getSite());
    assertEquals("api-key", config.getApiKey());
    assertEquals("app-key", config.getApplicationKey());
  }
}
