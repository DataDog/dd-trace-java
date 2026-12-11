package datadog.trace.api.civisibility;

import static datadog.config.Lifecycle.BUILD_TIME;
import static java.util.Collections.unmodifiableList;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The CI Visibility test execution settings: the test skipping, the automatic test retries, the
 * early flake detection, the impacted and known tests, the test management and the test order. The
 * switches of the test skipping, the retries, the early flake detection and the test management,
 * and the test order, decide which instrumentations are applied, so they are build-time.
 */
@ConfigGroup
public abstract class CiVisibilityExecutionConfig {
  private static final Logger log = LoggerFactory.getLogger(CiVisibilityExecutionConfig.class);
  private static final int DYNAMIC_ATR_BUCKET_COUNT = 5;
  private static final int MAX_DYNAMIC_ATR_RETRIES_PER_BUCKET = 20;

  /** The key of the CI Visibility test execution settings, to load them from a config. */
  public static final ConfigGroupKey<CiVisibilityExecutionConfig>
      CI_VISIBILITY_EXECUTION_CONFIG_DESC = CiVisibilityExecutionConfigDescriptor.INSTANCE;

  /**
   * Tells whether the tests that the backend selects are skipped.
   *
   * @return whether the test skipping is enabled
   */
  @ConfigKey(value = "DD_CIVISIBILITY_TEST_SKIPPING_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean testSkippingEnabled();

  /**
   * Tells whether the failed tests are retried.
   *
   * @return whether the automatic test retries are enabled
   */
  @ConfigKey(value = "DD_CIVISIBILITY_FLAKY_RETRY_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean flakyRetryEnabled();

  /**
   * Tells whether the new tests are run several times to detect flakiness.
   *
   * @return whether the early flake detection is enabled
   */
  @ConfigKey(value = "DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean earlyFlakeDetectionEnabled();

  /**
   * Tells whether the tests are quarantined, disabled or attempted to fix as the backend says.
   *
   * @return whether the test management is enabled
   */
  @ConfigKey(value = "DD_TEST_MANAGEMENT_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean testManagementEnabled();

  /**
   * Returns the order the tests run in.
   *
   * @return the order, such as {@code FAILFAST}, or {@code null} for the framework order
   */
  @ConfigKey(value = "DD_CIVISIBILITY_TEST_ORDER", lifecycle = BUILD_TIME)
  @Nullable
  public abstract String testOrder();

  /**
   * Tells whether the Intelligent Test Runner is enabled.
   *
   * @return whether the Intelligent Test Runner is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_ITR_ENABLED")
  public abstract boolean itrEnabled();

  /**
   * Tells whether the tests impacted by the changes are detected.
   *
   * @return whether the impacted tests detection is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_IMPACTED_TESTS_DETECTION_ENABLED")
  public abstract boolean impactedTestsDetectionEnabled();

  /**
   * Tells whether the known tests are requested from the backend.
   *
   * @return whether the known tests request is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_KNOWN_TESTS_REQUEST_ENABLED")
  public abstract boolean knownTestsRequestEnabled();

  /**
   * Tells whether only the tests known to be flaky are retried.
   *
   * @return whether only the known flaky tests are retried
   */
  @ConfigKey("DD_CIVISIBILITY_FLAKY_RETRY_ONLY_KNOWN_FLAKES")
  public abstract boolean flakyRetryOnlyKnownFlakes();

  /**
   * Returns the smallest number of tests from which the early flake detection is limited.
   *
   * @return the number of tests
   */
  @ConfigKey("DD_CIVISIBILITY_EARLY_FLAKE_DETECTION_LOWER_LIMIT")
  public abstract int earlyFlakeDetectionLowerLimit();

  /**
   * Returns the largest number of executions of a failed test, the first one included.
   *
   * @return the number of executions
   */
  @ConfigKey("DD_CIVISIBILITY_FLAKY_RETRY_COUNT")
  public abstract int flakyRetryCount();

  /**
   * Returns the largest number of retries of all the failed tests.
   *
   * @return the number of retries
   */
  @ConfigKey("DD_CIVISIBILITY_TOTAL_FLAKY_RETRY_COUNT")
  public abstract int totalFlakyRetryCount();

  /**
   * Tells whether the number of retries of a failed test depends on its duration.
   *
   * @return whether the dynamic automatic test retries are enabled
   */
  @ConfigKey("DD_CIVISIBILITY_DYNAMIC_ATR_ENABLED")
  public abstract boolean dynamicAtrEnabled();

  @ConfigKey("DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS")
  @Nullable
  abstract List<String> configuredDynamicAtrBuckets();

  /**
   * Returns the number of attempts to fix a test.
   *
   * @return the number of attempts, or {@code null} for the backend one
   */
  @ConfigKey("DD_TEST_MANAGEMENT_ATTEMPT_TO_FIX_RETRIES")
  @Nullable
  public abstract Integer testManagementAttemptToFixRetries();

  /**
   * Tells whether the failed tests are replayed with Dynamic Instrumentation.
   *
   * @return whether the failed test replay is enabled
   */
  @ConfigKey("DD_TEST_FAILED_TEST_REPLAY_ENABLED")
  public abstract boolean failedTestReplayEnabled();

  /**
   * Tells whether a policy can change how the tests are executed: the automatic test retries, the
   * early flake detection or the test management.
   *
   * @return whether the execution policies are enabled
   */
  @Derived
  public boolean executionPoliciesEnabled() {
    return flakyRetryEnabled() || earlyFlakeDetectionEnabled() || testManagementEnabled();
  }

  /**
   * Returns the numbers of retries of the dynamic automatic test retries, one per test duration
   * bucket.
   *
   * @return the five unmodifiable numbers of retries, or {@code null} if the dynamic retries are
   *     disabled, or the buckets unset or invalid
   */
  @Derived
  @Nullable
  public List<Integer> dynamicAtrBuckets() {
    return dynamicAtrEnabled() ? parseDynamicAtrBuckets(configuredDynamicAtrBuckets()) : null;
  }

  @Nullable
  private static List<Integer> parseDynamicAtrBuckets(@Nullable List<String> configuredBuckets) {
    if (configuredBuckets == null || configuredBuckets.isEmpty()) {
      return null;
    }
    if (configuredBuckets.size() != DYNAMIC_ATR_BUCKET_COUNT) {
      logInvalidDynamicAtrBuckets(configuredBuckets);
      return null;
    }

    List<Integer> buckets = new ArrayList<>(configuredBuckets.size());
    try {
      for (String value : configuredBuckets) {
        int retries = Integer.parseInt(value);
        if (retries < 1 || retries > MAX_DYNAMIC_ATR_RETRIES_PER_BUCKET) {
          logInvalidDynamicAtrBuckets(configuredBuckets);
          return null;
        }
        buckets.add(retries);
      }
      return unmodifiableList(buckets);
    } catch (NumberFormatException e) {
      logInvalidDynamicAtrBuckets(configuredBuckets);
      return null;
    }
  }

  private static void logInvalidDynamicAtrBuckets(List<String> configuredBuckets) {
    log.warn(
        "Invalid DD_CIVISIBILITY_DYNAMIC_ATR_BUCKETS value '{}'; expected five comma-separated"
            + " integers in [1, {}]",
        String.join(",", configuredBuckets),
        MAX_DYNAMIC_ATR_RETRIES_PER_BUCKET);
  }
}
