package datadog.trace.api.jmx;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.jmx.JmxFetchConfig.JMX_FETCH_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import java.util.List;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class JmxFetchConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    JmxFetchConfig config = TestConfigs.create(JMX_FETCH_CONFIG_DESC);

    assertEquals(emptyMap(), config.tags());
    assertTrue(config.enabled());
    assertEquals(15, config.startDelay());
    assertNull(config.configDir());
    assertEquals(emptyList(), config.configs());
    assertEquals(emptyList(), config.metricsConfigs());
    assertNull(config.checkPeriod());
    assertNull(config.initialRefreshBeansPeriod());
    assertNull(config.refreshBeansPeriod());
    assertFalse(config.multipleRuntimeServicesEnabled());
    assertEquals(10, config.multipleRuntimeServicesLimit());
  }

  @Test
  void readsConfiguredValues() {
    JmxFetchConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_JMX_TAGS", "team:metrics")
            .set("DD_JMXFETCH_ENABLED", "false")
            .set("DD_DOGSTATSD_START_DELAY", "0")
            .set("DD_JMXFETCH_CONFIG_DIR", "/etc/jmxfetch")
            .set("DD_JMXFETCH_CONFIG", "a.yaml,b.yaml")
            .set("DD_JMXFETCH_METRICS_CONFIGS", "/foo.yaml")
            .set("DD_JMXFETCH_CHECK_PERIOD", "100")
            .set("DD_JMXFETCH_INITIAL_REFRESH_BEANS_PERIOD", "150")
            .set("DD_JMXFETCH_REFRESH_BEANS_PERIOD", "200")
            .set("DD_JMXFETCH_MULTIPLE_RUNTIME_SERVICES_ENABLED", "true")
            .set("DD_JMXFETCH_MULTIPLE_RUNTIME_SERVICES_LIMIT", "3")
            .build()
            .load(JMX_FETCH_CONFIG_DESC);

    assertEquals(singletonMap("team", "metrics"), config.tags());
    assertFalse(config.enabled());
    assertEquals(0, config.startDelay());
    assertEquals("/etc/jmxfetch", config.configDir());
    assertEquals(asList("a.yaml", "b.yaml"), config.configs());
    assertEquals(asList("/foo.yaml"), config.metricsConfigs());
    assertEquals(100, config.checkPeriod());
    assertEquals(150, config.initialRefreshBeansPeriod());
    assertEquals(200, config.refreshBeansPeriod());
    assertTrue(config.multipleRuntimeServicesEnabled());
    assertEquals(3, config.multipleRuntimeServicesLimit());
  }

  @TableTest({
    "scenario                | delay | jmxFetchDelay | expected",
    "default                 |       |               | 15      ",
    "key                     | 5     |               | 5       ",
    "JMXFetch alias          |       | 7             | 7       ",
    "key wins over the alias | 5     | 7             | 5       "
  })
  void readsTheStartDelay(@Nullable String delay, @Nullable String jmxFetchDelay, int expected) {
    JmxFetchConfig config =
        TestConfigs.create(
            JMX_FETCH_CONFIG_DESC,
            "DD_DOGSTATSD_START_DELAY",
            delay,
            "DD_JMXFETCH_START_DELAY",
            jmxFetchDelay);

    assertEquals(expected, config.startDelay());
  }

  @TableTest({
    "scenario        | value              | expected            ",
    "blank           | ' '                | []                  ",
    "one file        | a.yaml             | [a.yaml]            ",
    "trimmed items   | ' a.yaml , b.yaml' | [a.yaml, b.yaml]    ",
    "empty item kept | 'a.yaml,,b.yaml'   | [a.yaml, '', b.yaml]"
  })
  void splitsTheConfigurationLists(String value, List<String> expected) {
    JmxFetchConfig config =
        TestConfigs.create(
            JMX_FETCH_CONFIG_DESC,
            "DD_JMXFETCH_CONFIG",
            value,
            "DD_JMXFETCH_METRICS_CONFIGS",
            value);

    assertEquals(expected, config.configs());
    assertEquals(expected, config.metricsConfigs());
  }

  @Test
  void holdsOnlyRuntimeSettings() {
    JmxFetchConfig config = TestConfigs.builder().buildTime().build().load(JMX_FETCH_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime("JmxFetchConfig.enabled()", "DD_JMXFETCH_ENABLED", config::enabled);
    assertRuntimeKeyAtBuildTime(
        "JmxFetchConfig.startDelay()", "DD_DOGSTATSD_START_DELAY", config::startDelay);
    assertRuntimeKeyAtBuildTime(
        "JmxFetchConfig.configuredTags()", "DD_TRACE_JMX_TAGS", config::tags);
  }
}
