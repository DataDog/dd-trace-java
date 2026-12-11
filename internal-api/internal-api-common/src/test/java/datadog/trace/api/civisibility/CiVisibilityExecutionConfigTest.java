package datadog.trace.api.civisibility;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.civisibility.CiVisibilityExecutionConfig.CI_VISIBILITY_EXECUTION_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import java.util.List;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CiVisibilityExecutionConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    CiVisibilityExecutionConfig config = TestConfigs.create(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertTrue(config.testSkippingEnabled());
    assertTrue(config.flakyRetryEnabled());
    assertTrue(config.earlyFlakeDetectionEnabled());
    assertTrue(config.testManagementEnabled());
    assertNull(config.testOrder());
    assertTrue(config.itrEnabled());
    assertTrue(config.impactedTestsDetectionEnabled());
    assertTrue(config.knownTestsRequestEnabled());
    assertFalse(config.flakyRetryOnlyKnownFlakes());
    assertEquals(30, config.earlyFlakeDetectionLowerLimit());
    assertEquals(5, config.flakyRetryCount());
    assertEquals(1000, config.totalFlakyRetryCount());
    assertFalse(config.dynamicAtrEnabled());
    assertNull(config.dynamicAtrBuckets());
    assertNull(config.testManagementAttemptToFixRetries());
    assertTrue(config.failedTestReplayEnabled());
    assertTrue(config.executionPoliciesEnabled());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_CIVISIBILITY_TEST_SKIPPING_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_FLAKY_RETRY_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_ENABLED 1 DEFAULT true",
            "DD_TEST_MANAGEMENT_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_TEST_ORDER 1 DEFAULT null",
            "DD_CIVISIBILITY_ITR_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_IMPACTED_TESTS_DETECTION_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_KNOWN_TESTS_REQUEST_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_FLAKY_RETRY_ONLY_KNOWN_FLAKES 1 DEFAULT false",
            "DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_LOWER_LIMIT 1 DEFAULT 30",
            "DD_CIVISIBILITY_FLAKY_RETRY_COUNT 1 DEFAULT 5",
            "DD_CIVISIBILITY_TOTAL_FLAKY_RETRY_COUNT 1 DEFAULT 1000",
            "DD_CIVISIBILITY_DYNAMIC_ATR_ENABLED 1 DEFAULT false",
            "DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS 1 DEFAULT null",
            "DD_TEST_MANAGEMENT_ATTEMPT_TO_FIX_RETRIES 1 DEFAULT null",
            "DD_TEST_FAILED_TEST_REPLAY_ENABLED 1 DEFAULT true"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    CiVisibilityExecutionConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_TEST_SKIPPING_ENABLED", "false")
            .set("DD_CIVISIBILITY_FLAKY_RETRY_ENABLED", "false")
            .set("DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_ENABLED", "false")
            .set("DD_TEST_MANAGEMENT_ENABLED", "false")
            .set("DD_CIVISIBILITY_TEST_ORDER", "FAILFAST")
            .set("DD_CIVISIBILITY_ITR_ENABLED", "false")
            .set("DD_CIVISIBILITY_IMPACTED_TESTS_DETECTION_ENABLED", "false")
            .set("DD_CIVISIBILITY_KNOWN_TESTS_REQUEST_ENABLED", "false")
            .set("DD_CIVISIBILITY_FLAKY_RETRY_ONLY_KNOWN_FLAKES", "true")
            .set("DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_LOWER_LIMIT", "3")
            .set("DD_CIVISIBILITY_FLAKY_RETRY_COUNT", "4")
            .set("DD_CIVISIBILITY_TOTAL_FLAKY_RETRY_COUNT", "40")
            .set("DD_CIVISIBILITY_DYNAMIC_ATR_ENABLED", "true")
            .set("DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS", "5,4,3,2,1")
            .set("DD_TEST_MANAGEMENT_ATTEMPT_TO_FIX_RETRIES", "7")
            .set("DD_TEST_FAILED_TEST_REPLAY_ENABLED", "false")
            .build()
            .load(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertFalse(config.testSkippingEnabled());
    assertFalse(config.flakyRetryEnabled());
    assertFalse(config.earlyFlakeDetectionEnabled());
    assertFalse(config.testManagementEnabled());
    assertEquals("FAILFAST", config.testOrder());
    assertFalse(config.itrEnabled());
    assertFalse(config.impactedTestsDetectionEnabled());
    assertFalse(config.knownTestsRequestEnabled());
    assertTrue(config.flakyRetryOnlyKnownFlakes());
    assertEquals(3, config.earlyFlakeDetectionLowerLimit());
    assertEquals(4, config.flakyRetryCount());
    assertEquals(40, config.totalFlakyRetryCount());
    assertTrue(config.dynamicAtrEnabled());
    assertEquals(asList(5, 4, 3, 2, 1), config.dynamicAtrBuckets());
    assertEquals(Integer.valueOf(7), config.testManagementAttemptToFixRetries());
    assertFalse(config.failedTestReplayEnabled());
    assertFalse(config.executionPoliciesEnabled());
  }

  @TableTest({
    "scenario       | buckets         | expected       ",
    "unset          |                 |                ",
    "blank          | ' '             |                ",
    "valid          | '5,4,3,2,1'     | [5, 4, 3, 2, 1]",
    "spaces         | '5, 4, 3, 2, 1' | [5, 4, 3, 2, 1]",
    "too few        | '5,4,3,2'       |                ",
    "trailing comma | '5,4,3,2,1,'    |                ",
    "zero           | '5,4,3,2,0'     |                ",
    "too many       | '5,4,3,2,21'    |                ",
    "not a number   | '5,4,3,2,nope'  |                "
  })
  void parsesTheDynamicAtrBuckets(@Nullable String buckets, @Nullable List<Integer> expected) {
    CiVisibilityExecutionConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_DYNAMIC_ATR_ENABLED", "true")
            .set("DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS", buckets)
            .build()
            .load(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertEquals(expected, config.dynamicAtrBuckets());
  }

  @Test
  void returnsUnmodifiableDynamicAtrBuckets() {
    CiVisibilityExecutionConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_DYNAMIC_ATR_ENABLED", "true")
            .set("DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS", "5,4,3,2,1")
            .build()
            .load(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertThrows(UnsupportedOperationException.class, () -> config.dynamicAtrBuckets().add(1));
  }

  @Test
  void ignoresTheDynamicAtrBucketsWhenTheDynamicRetriesAreDisabled() {
    CiVisibilityExecutionConfig config =
        TestConfigs.create(
            CI_VISIBILITY_EXECUTION_CONFIG_DESC,
            "DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS",
            "5,4,3,2,1");

    assertNull(config.dynamicAtrBuckets());
  }

  @TableTest({
    "scenario        | retries | efd   | management | expected",
    "all disabled    | false   | false | false      | false   ",
    "retries         | true    | false | false      | true    ",
    "flake detection | false   | true  | false      | true    ",
    "test management | false   | false | true       | true    "
  })
  void tellsWhetherTheExecutionPoliciesAreEnabled(
      boolean retries, boolean efd, boolean management, boolean expected) {
    CiVisibilityExecutionConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_FLAKY_RETRY_ENABLED", String.valueOf(retries))
            .set("DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_ENABLED", String.valueOf(efd))
            .set("DD_TEST_MANAGEMENT_ENABLED", String.valueOf(management))
            .build()
            .load(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertEquals(expected, config.executionPoliciesEnabled());
  }

  @Test
  void readsTheBuildTimeSwitchesFromABuildTimeConfig() {
    CiVisibilityExecutionConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_TEST_SKIPPING_ENABLED", "false")
            .set("DD_CIVISIBILITY_FLAKY_RETRY_ENABLED", "false")
            .set("DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_ENABLED", "false")
            .set("DD_TEST_MANAGEMENT_ENABLED", "false")
            .set("DD_CIVISIBILITY_TEST_ORDER", "FAILFAST")
            .buildTime()
            .build()
            .load(CI_VISIBILITY_EXECUTION_CONFIG_DESC);

    assertFalse(config.testSkippingEnabled());
    assertFalse(config.flakyRetryEnabled());
    assertFalse(config.earlyFlakeDetectionEnabled());
    assertFalse(config.testManagementEnabled());
    assertEquals("FAILFAST", config.testOrder());
    assertFalse(config.executionPoliciesEnabled());
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityExecutionConfig.itrEnabled()",
        "DD_CIVISIBILITY_ITR_ENABLED",
        config::itrEnabled);
    assertRuntimeKeyAtBuildTime(
        "CiVisibilityExecutionConfig.dynamicAtrEnabled()",
        "DD_CIVISIBILITY_DYNAMIC_ATR_ENABLED",
        config::dynamicAtrBuckets);
  }
}
