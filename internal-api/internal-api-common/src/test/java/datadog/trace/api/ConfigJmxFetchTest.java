package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.DOGSTATSD_START_DELAY;
import static datadog.trace.api.config.GeneralConfig.RUNTIME_METRICS_ENABLED;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_CONFIG;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_CONFIG_DIR;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_ENABLED;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_INITIAL_REFRESH_BEANS_PERIOD;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_MULTIPLE_RUNTIME_SERVICES_ENABLED;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_MULTIPLE_RUNTIME_SERVICES_LIMIT;
import static datadog.trace.api.config.JmxFetchConfig.JMX_FETCH_START_DELAY;
import static datadog.trace.api.config.JmxFetchConfig.JMX_TAGS;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the JMXFetch config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigJmxFetchTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = JMX_FETCH_CONFIG_DIR, value = "/etc/jmxfetch")
  @WithConfig(key = JMX_FETCH_CONFIG, value = "a.yaml,b.yaml")
  @WithConfig(key = JMX_FETCH_INITIAL_REFRESH_BEANS_PERIOD, value = "150")
  @WithConfig(key = JMX_FETCH_MULTIPLE_RUNTIME_SERVICES_ENABLED, value = "true")
  @WithConfig(key = JMX_FETCH_MULTIPLE_RUNTIME_SERVICES_LIMIT, value = "3")
  @WithConfig(key = JMX_FETCH_START_DELAY, value = "7")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertTrue(config.isJmxFetchEnabled());
    assertEquals("/etc/jmxfetch", config.getJmxFetchConfigDir());
    assertEquals(asList("a.yaml", "b.yaml"), config.getJmxFetchConfigs());
    assertEquals(150, config.getJmxFetchInitialRefreshBeansPeriod());
    assertTrue(config.isJmxFetchMultipleRuntimeServicesEnabled());
    assertEquals(3, config.getJmxFetchMultipleRuntimeServicesLimit());
    assertEquals(7, config.getDogStatsDStartDelay());
  }

  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = RUNTIME_METRICS_ENABLED, value = "false")
  @WithConfig(key = JMX_FETCH_ENABLED, value = "true")
  void disablesJmxFetchWithTheRuntimeMetrics() {
    Config config = Config.get();

    assertFalse(config.isJmxFetchEnabled());
    assertTrue(config.getJmxFetchConfig().enabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(JMX_FETCH_ENABLED, "false");
    properties.setProperty(DOGSTATSD_START_DELAY, "0");
    properties.setProperty(JMX_TAGS, "team:metrics");

    Config config = Config.get(properties);

    assertFalse(config.getJmxFetchConfig().enabled());
    assertEquals(0, config.getJmxFetchConfig().startDelay());
    assertEquals("metrics", config.getMergedJmxTags().get("team"));
    assertTrue(Config.get().getJmxFetchConfig().enabled());
  }
}
