package datadog.trace.civisibility.test;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_MOCKS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestMetadata;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker.ExecutionOutcome;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.tag.RetryReason;
import datadog.trace.api.civisibility.telemetry.tag.SkipReason;
import datadog.trace.civisibility.config.DynamicAutoTestRetrySettings;
import datadog.trace.civisibility.config.EarlyFlakeDetectionSettings;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.config.TestManagementSettings;
import datadog.trace.civisibility.execution.AttemptToFix;
import datadog.trace.civisibility.execution.DynamicAutoTestRetry;
import datadog.trace.civisibility.execution.Quarantine;
import datadog.trace.civisibility.execution.Regular;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ExecutionStrategyTest {

  private final TestFQN testFQN = new TestFQN("suite", "name");
  private final TestIdentifier testID = new TestIdentifier(testFQN, null);

  @Test
  void testDisabledAndItr() {
    // setup
    TestManagementSettings testManagementSettings =
        mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(testManagementSettings.isEnabled()).thenReturn(true);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(testManagementSettings);
    when(executionSettings.isDisabled(testFQN)).thenReturn(true);
    when(executionSettings.isTestSkippingEnabled()).thenReturn(true);
    when(executionSettings.getSkippableTests())
        .thenReturn(singletonMap(testID, new TestMetadata(false)));

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings);

    // expect
    assertEquals(SkipReason.DISABLED, strategy.skipReason(testID));
  }

  @Test
  void testAttemptToFixAndItr() {
    // setup
    TestManagementSettings testManagementSettings =
        mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(testManagementSettings.isEnabled()).thenReturn(true);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(testManagementSettings);
    when(executionSettings.isAttemptToFix(testFQN)).thenReturn(true);
    when(executionSettings.isTestSkippingEnabled()).thenReturn(true);
    when(executionSettings.getSkippableTests())
        .thenReturn(singletonMap(testID, new TestMetadata(false)));

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings);

    // expect
    assertNull(strategy.skipReason(testID));
  }

  @Test
  void testAttemptToFixAndAtr() {
    // setup
    TestManagementSettings testManagementSettings =
        mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(testManagementSettings.isEnabled()).thenReturn(true);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(testManagementSettings);
    when(executionSettings.isAttemptToFix(testFQN)).thenReturn(true);
    when(executionSettings.isFlakyTestRetriesEnabled()).thenReturn(true);
    when(executionSettings.isFlaky(testFQN)).thenReturn(true);

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings);

    // expect
    assertEquals(
        AttemptToFix.class,
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList()).getClass());
  }

  @TableTest({
    "scenario                                 | retryOnlyKnownFlakes | flakyDataAvailable | knownFlaky | expectedPolicy                                    ",
    "retry all flakes                         | false                | true               | false      | datadog.trace.civisibility.execution.AutoTestRetry",
    "retry only known flakes, not known flaky | true                 | true               | false      | datadog.trace.civisibility.execution.Regular      ",
    "retry only known flakes, known flaky     | true                 | true               | true       | datadog.trace.civisibility.execution.AutoTestRetry",
    "retry only known flakes, no flaky data   | true                 | false              | false      | datadog.trace.civisibility.execution.AutoTestRetry"
  })
  void testAtrApplicability(
      boolean retryOnlyKnownFlakes,
      boolean flakyDataAvailable,
      boolean knownFlaky,
      Class<?> expectedPolicy) {
    // setup
    Config config = mock(Config.class, RETURNS_MOCKS);
    when(config.isCiVisibilityFlakyRetryOnlyKnownFlakes()).thenReturn(retryOnlyKnownFlakes);
    when(config.getCiVisibilityFlakyRetryCount()).thenReturn(5);
    when(config.getCiVisibilityTotalFlakyRetryCount()).thenReturn(100);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(TestManagementSettings.DEFAULT);
    when(executionSettings.getEarlyFlakeDetectionSettings())
        .thenReturn(EarlyFlakeDetectionSettings.DEFAULT);
    when(executionSettings.getDynamicAutoTestRetrySettings())
        .thenReturn(DynamicAutoTestRetrySettings.DEFAULT);
    when(executionSettings.isFlakyTestRetriesEnabled()).thenReturn(true);
    when(executionSettings.isFlakyTestsDataAvailable()).thenReturn(flakyDataAvailable);
    when(executionSettings.isFlaky(testFQN)).thenReturn(knownFlaky);

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings, config);

    // expect
    assertEquals(
        expectedPolicy,
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList()).getClass());
  }

  @Test
  void testAttemptToFixAndEfd() {
    // setup
    TestManagementSettings testManagementSettings =
        mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(testManagementSettings.isEnabled()).thenReturn(true);
    when(testManagementSettings.getAttemptToFixRetries()).thenReturn(20);

    EarlyFlakeDetectionSettings earlyFlakeDetectionSettings =
        mock(EarlyFlakeDetectionSettings.class, RETURNS_MOCKS);
    when(earlyFlakeDetectionSettings.isEnabled()).thenReturn(true);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(testManagementSettings);
    when(executionSettings.getEarlyFlakeDetectionSettings())
        .thenReturn(earlyFlakeDetectionSettings);
    when(executionSettings.isAttemptToFix(testFQN)).thenReturn(true);
    when(executionSettings.isKnownTestsDataAvailable()).thenReturn(true);
    when(executionSettings.isKnown(testFQN)).thenReturn(false);

    // when
    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings);
    TestExecutionPolicy policy =
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList());

    // then
    assertEquals(AttemptToFix.class, policy.getClass());

    // when
    ExecutionOutcome outcome = policy.registerExecution(TestStatus.pass, 0);

    // then
    assertNull(outcome.retryReason()); // first execution is not a retry

    // when
    ExecutionOutcome secondOutcome = policy.registerExecution(TestStatus.pass, 0);

    // then
    assertEquals(RetryReason.attemptToFix, secondOutcome.retryReason());
  }

  @Test
  void testDynamicAtr() {
    // setup
    DynamicAutoTestRetrySettings dynamicAtrSettings =
        DynamicAutoTestRetrySettings.create(true, null, emptyList());

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(TestManagementSettings.DEFAULT);
    when(executionSettings.isFlakyTestRetriesEnabled()).thenReturn(true);
    when(executionSettings.isFlakyTestsDataAvailable()).thenReturn(false);
    when(executionSettings.getDynamicAutoTestRetrySettings()).thenReturn(dynamicAtrSettings);

    Config config = mock(Config.class, RETURNS_MOCKS);
    when(config.getCiVisibilityTotalFlakyRetryCount()).thenReturn(1000);
    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings, config);

    // expect
    assertEquals(
        DynamicAutoTestRetry.class,
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList()).getClass());
  }

  @Test
  void testRetriesUnsupportedSkipsEfdWithoutIncrementingUsageAndPreservesQuarantine() {
    EarlyFlakeDetectionSettings efdSettings =
        mock(EarlyFlakeDetectionSettings.class, RETURNS_MOCKS);
    when(efdSettings.isEnabled()).thenReturn(true);
    when(efdSettings.getFaultySessionThreshold()).thenReturn(0);

    TestManagementSettings tmSettings = mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(tmSettings.isEnabled()).thenReturn(true);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(tmSettings);
    when(executionSettings.getEarlyFlakeDetectionSettings()).thenReturn(efdSettings);
    when(executionSettings.isKnownTestsDataAvailable()).thenReturn(true);
    when(executionSettings.isKnown(testFQN)).thenReturn(false);
    when(executionSettings.isQuarantined(testFQN)).thenReturn(true);

    Config config = mock(Config.class, RETURNS_MOCKS);
    when(config.getCiVisibilityEarlyFlakeDetectionLowerLimit()).thenReturn(0);

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings, config);

    TestExecutionPolicy quarantinedPolicy =
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList(), false);
    assertEquals(Quarantine.class, quarantinedPolicy.getClass());
    assertTrue(quarantinedPolicy.suppressFailures());
    assertFalse(strategy.isEFDLimitReached());

    when(executionSettings.isQuarantined(testFQN)).thenReturn(false);
    TestExecutionPolicy regularPolicy =
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList(), false);
    assertEquals(Regular.INSTANCE, regularPolicy);
    assertFalse(strategy.isEFDLimitReached());
  }

  @Test
  void testRetriesUnsupportedSkipsAtrAndPreservesQuarantine() {
    TestManagementSettings tmSettings = mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(tmSettings.isEnabled()).thenReturn(true);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(tmSettings);
    when(executionSettings.getEarlyFlakeDetectionSettings())
        .thenReturn(EarlyFlakeDetectionSettings.DEFAULT);
    when(executionSettings.getDynamicAutoTestRetrySettings())
        .thenReturn(DynamicAutoTestRetrySettings.DEFAULT);
    when(executionSettings.isFlakyTestRetriesEnabled()).thenReturn(true);
    when(executionSettings.isFlaky(testFQN)).thenReturn(true);
    when(executionSettings.isQuarantined(testFQN)).thenReturn(true);

    Config config = mock(Config.class, RETURNS_MOCKS);
    when(config.getCiVisibilityFlakyRetryCount()).thenReturn(5);
    when(config.getCiVisibilityTotalFlakyRetryCount()).thenReturn(100);

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings, config);

    TestExecutionPolicy quarantinedPolicy =
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList(), false);
    assertEquals(Quarantine.class, quarantinedPolicy.getClass());

    when(executionSettings.isQuarantined(testFQN)).thenReturn(false);
    TestExecutionPolicy regularPolicy =
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList(), false);
    assertEquals(Regular.INSTANCE, regularPolicy);
  }

  @Test
  void testRetriesUnsupportedReturnsSingleAttemptToFixEvenWhenQuarantined() {
    TestManagementSettings tmSettings = mock(TestManagementSettings.class, RETURNS_MOCKS);
    when(tmSettings.isEnabled()).thenReturn(true);
    when(tmSettings.getAttemptToFixRetries()).thenReturn(5);

    ExecutionSettings executionSettings = mock(ExecutionSettings.class, RETURNS_MOCKS);
    when(executionSettings.getTestManagementSettings()).thenReturn(tmSettings);
    when(executionSettings.isAttemptToFix(testFQN)).thenReturn(true);
    when(executionSettings.isQuarantined(testFQN)).thenReturn(true);

    ExecutionStrategy strategy = givenAnExecutionStrategy(executionSettings);

    TestExecutionPolicy policy =
        strategy.executionPolicy(testID, TestSourceData.UNKNOWN, emptyList(), false);
    assertEquals(AttemptToFix.class, policy.getClass());
    assertTrue(policy.applicable());
    assertFalse(policy.suppressFailures());

    ExecutionOutcome passOutcome = policy.registerExecution(TestStatus.pass, 0);
    assertTrue(passOutcome.lastExecution());
    assertFalse(policy.applicable());
    assertFalse(((AttemptToFix) policy).hasConclusiveResult());
  }

  private static ExecutionStrategy givenAnExecutionStrategy(ExecutionSettings executionSettings) {
    return givenAnExecutionStrategy(executionSettings, Config.get());
  }

  private static ExecutionStrategy givenAnExecutionStrategy(
      ExecutionSettings executionSettings, Config config) {
    SourcePathResolver resolver = mock(SourcePathResolver.class, RETURNS_MOCKS);
    LinesResolver linesResolver = mock(LinesResolver.class, RETURNS_MOCKS);

    return new ExecutionStrategy(config, executionSettings, resolver, linesResolver);
  }
}
