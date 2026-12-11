package datadog.trace.api;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_DYNAMIC_ATR_BUCKETS;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_DYNAMIC_ATR_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_FLAKY_RETRY_COUNT;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_TEST_ORDER;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_TEST_SKIPPING_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.TEST_MANAGEMENT_ENABLED;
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

/** Tests that {@link Config} reads the CI Visibility test execution group. */
@ExtendWith(WithConfigExtension.class)
class ConfigCiVisibilityExecutionTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = CIVISIBILITY_TEST_SKIPPING_ENABLED, value = "false")
  @WithConfig(key = CIVISIBILITY_TEST_ORDER, value = "FAILFAST")
  @WithConfig(key = TEST_MANAGEMENT_ENABLED, value = "false")
  @WithConfig(key = CIVISIBILITY_DYNAMIC_ATR_ENABLED, value = "true")
  @WithConfig(key = CIVISIBILITY_DYNAMIC_ATR_BUCKETS, value = "5,4,3,2,1")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertFalse(config.isCiVisibilityTestSkippingEnabled());
    assertEquals("FAILFAST", config.getCiVisibilityTestOrder());
    assertFalse(config.isCiVisibilityTestManagementEnabled());
    assertTrue(config.isCiVisibilityDynamicAtrEnabled());
    assertEquals(asList(5, 4, 3, 2, 1), config.getCiVisibilityDynamicAtrBuckets());
    assertTrue(config.isCiVisibilityExecutionPoliciesEnabled());
  }

  @Test
  void readsTheDefaults() {
    Config config = Config.get();

    assertTrue(config.getCiVisibilityExecutionConfig().testSkippingEnabled());
    assertNull(config.getCiVisibilityExecutionConfig().testOrder());
    assertEquals(5, config.getCiVisibilityExecutionConfig().flakyRetryCount());
  }

  @Test
  void readsTheGroupFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(CIVISIBILITY_FLAKY_RETRY_COUNT, "2");

    Config config = Config.get(properties);

    assertEquals(2, config.getCiVisibilityExecutionConfig().flakyRetryCount());
    assertEquals(5, Config.get().getCiVisibilityExecutionConfig().flakyRetryCount());
  }
}
