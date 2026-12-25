import datadog.environment.JavaVirtualMachine
import datadog.trace.api.DisableTestTrace
import datadog.trace.api.civisibility.config.TestFQN
import datadog.trace.api.civisibility.config.TestIdentifier
import datadog.trace.civisibility.CiVisibilityInstrumentationTest
import datadog.trace.instrumentation.karate.KarateUtils
import datadog.trace.instrumentation.karate.TestEventsHandlerHolder
import org.example.*
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.engine.JupiterTestEngine
import org.junit.platform.engine.DiscoverySelector
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.core.LauncherConfig
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import spock.lang.IgnoreIf

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

import static datadog.trace.api.civisibility.execution.TestStatus.fail
import static datadog.trace.api.civisibility.execution.TestStatus.pass
import static datadog.trace.api.civisibility.execution.TestStatus.skip
import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass

import datadog.trace.api.civisibility.telemetry.tag.RetryReason

@IgnoreIf(reason = "Karate does not support Java 24+ yet: https://github.com/karatelabs/karate/blob/master/.github/workflows/jdk-compat.yml#L18", value = {
  JavaVirtualMachine.isJavaVersionAtLeast(24)
})
@DisableTestTrace(reason = "avoid self-tracing")
class KarateForkedTest extends CiVisibilityInstrumentationTest {

  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig("karate.output.dir", KarateReports.OUTPUT_DIRECTORY, false)
  }

  def "test automation exclusions preserve a blocking failure and execute once"() {
    given:
    def id = new TestFQN("[org/example/test_automation_excluded] automation exclusions", "protected_failure")
    givenDisabledTests([id])
    givenQuarantinedTests([id])
    givenAttemptToFixTests([id])
    givenFlakyRetryEnabled(true)
    givenFlakyTests([id])
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestAutomationExcludedKarate], false)

    then:
    TEST_WRITER.toList().flatten().count { it.getTag("test.name") == "protected_failure" } == 1
    def testSpan = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "protected_failure" }
    testSpan != null
    testSpan.getTag("test.test_management.no_auto_retry") == true
    testSpan.getTag("test.test_management.prevent_failure_suppression") == true
    testSpan.getTag("test.test_management.is_test_disabled") == true
    testSpan.getTag("test.test_management.is_quarantined") == true
    testSpan.getTag("test.test_management.is_attempt_to_fix") == true
    testSpan.getTag("test.test_management.attempt_to_fix_passed") == null
  }

  def "test overlapping runs of a feature report one suite each"() {
    when:
    runTests([TestSucceedOverlappingRunnersKarate], true)

    then:
    def spans = TEST_WRITER.toList().flatten()
    def suiteIds = spans.findAll { it.getTag("span.kind") == "test_suite_end" }.collect { it.getTag("test_suite_id") }
    def testSuiteIds = spans.findAll { it.getTag("span.kind") == "test" }.collect { it.getTag("test_suite_id") }
    suiteIds.size() == 2
    suiteIds.toSet().size() == 2
    testSuiteIds.toSet() == suiteIds.toSet()
  }

  def "test #testcaseName"() {
    Assumptions.assumeTrue(assumption)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName            | success | tests                          | assumption
    "test-succeed"          | true    | [TestSucceedKarate]            | true
    "test-succeed-parallel" | true    | [TestSucceedParallelKarate]    | true
    "test-with-setup"       | true    | [TestWithSetupKarate]          | KarateUtils.isSetupTagSupported(KarateUtils.getKarateVersion())
    "test-parameterized"    | true    | [TestParameterizedKarate]      | true
    "test-failed"           | false   | [TestFailedKarate]             | true
    "test-skipped-feature"  | true    | [TestSkippedFeatureKarate]     | true
    "test-built-in-retry"   | true    | [TestFailedBuiltInRetryKarate] | true
  }

  def "test ITR #testcaseName"() {
    Assumptions.assumeTrue(KarateUtils.isSkippingSupported(KarateUtils.getKarateVersion()))

    givenSkippableTests(skippedTests)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                      | tests                     | skippedTests
    "test-itr-skipping"               | [TestSucceedKarate]       | [new TestIdentifier("[org/example/test_succeed] test succeed", "first scenario", null)]
    "test-itr-skipping-parameterized" | [TestParameterizedKarate] | [
      new TestIdentifier("[org/example/test_parameterized] test parameterized", "first scenario as an outline", '{"param":"\'a\'","value":"aa"}')
    ]
    "test-itr-unskippable"            | [TestUnskippableKarate]   | [new TestIdentifier("[org/example/test_unskippable] test unskippable", "first scenario", null)]
  }

  def "test flaky retries #testcaseName"() {
    givenFlakyRetryEnabled(true)
    givenFlakyTests(retriedTests)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                 | success | tests                              | retriedTests
    "test-failed"                | false   | [TestFailedKarate]                 | []
    "test-retry-failed"          | false   | [TestFailedKarate]                 | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
    "test-failed-then-succeed"   | true    | [TestFailedThenSucceedKarate]      | [new TestFQN("[org/example/test_failed_then_succeed] test failed", "flaky scenario")]
    "test-retry-continue-on-step-failure" | true | [TestContinueOnStepFailureKarate] | [
      new TestFQN("[org/example/test_continue_on_step_failure] test continue on step failure", "flaky scenario")
    ]
    "test-retry-parameterized"   | false   | [TestFailedParameterizedKarate]    | [
      new TestFQN("[org/example/test_failed_parameterized] test parameterized", "first scenario as an outline")
    ]
  }

  def "test early flakiness detection #testcaseName"() {
    Assumptions.assumeTrue(assumption)

    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(knownTestsList)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                        | tests                              | knownTestsList                                                                                       | assumption
    "test-efd-known-test"               | [TestSucceedOneCaseKarate]         | [new TestFQN("[org/example/test_succeed_one_case] test succeed", "first scenario")]                 | true
    "test-efd-known-parameterized-test" | [TestParameterizedKarate]          | [
      new TestFQN("[org/example/test_parameterized] test parameterized", "first scenario as an outline")
    ]                                                                                                                                                           | true
    "test-efd-new-test"                 | [TestSucceedOneCaseKarate]         | []                                                                                                   | true
    "test-efd-new-parameterized-test"   | [TestParameterizedKarate]          | []                                                                                                   | true
    "test-efd-new-slow-test"            | [TestSucceedKarateSlow]            | []                                                                                                   | true // is executed only twice
    "test-efd-faulty-session-threshold" | [TestParameterizedMoreCasesKarate] | []                                                                                                   | true
    "test-efd-skip-new-test"            | [TestSucceedKarateSkipEfd]         | []                                                                                                   | true
    "test-efd-setup"                    | [TestWithSetupKarate]              | []                                                                                                   | KarateUtils.isSetupTagSupported(KarateUtils.getKarateVersion())
    "test-efd-called-feature"           | [TestSucceedCalledFeatureKarate]   | [new TestFQN("[org/example/test_called_feature] test called feature", "caller")]                   | true
  }

  def "test early flakiness detection mixed outcomes suppress failure and pass build (#testcaseName)"() {
    given:
    Flaky.resetEfd()
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([testClass], true)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 2
    testSpans[0].getTag("test.status") == firstStatus
    testSpans[0].getTag("test.failure_suppressed") == (firstStatus == fail ? true : null)
    testSpans[0].getTag("test.final_status") == null
    testSpans[1].getTag("test.status") == secondStatus
    testSpans[1].getTag("test.is_retry") == true
    testSpans[1].getTag("test.retry_reason") == RetryReason.efd
    testSpans[1].getTag("test.failure_suppressed") == (secondStatus == fail ? true : null)
    testSpans[1].getTag("test.final_status") == pass
    testSpans[1].getTag("test.has_failed_all_retries") == null
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status") == pass }

    where:
    testcaseName | testClass                   | firstStatus | secondStatus
    "fail-pass"  | TestFailedThenPassEfdKarate | fail        | pass
    "pass-fail"  | TestSucceedThenFailEfdKarate | pass       | fail
  }

  def "test early flakiness detection fail then abort preserves build failure"() {
    given:
    Flaky.resetEfd()
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFailedThenAbortEfdKarate], false)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 2
    testSpans[0].getTag("test.status") == fail
    testSpans[0].getTag("test.failure_suppressed") == true
    testSpans[0].getTag("test.final_status") == null
    testSpans[1].getTag("test.status") == skip
    testSpans[1].getTag("test.is_retry") == true
    testSpans[1].getTag("test.retry_reason") == RetryReason.efd
    testSpans[1].getTag("test.failure_suppressed") == null
    testSpans[1].getTag("test.final_status") == fail
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status") == fail }
  }

  def "test early flakiness detection very slow failing test runs once and fails build"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFailedVerySlowEfdKarate], false)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 1
    testSpans[0].getTag("test.status") == fail
    testSpans[0].getTag("test.failure_suppressed") == null
    testSpans[0].getTag("test.final_status") == fail
    testSpans[0].getTag("test.has_failed_all_retries") == null
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status") == fail }
  }

  def "test quarantined #testcaseName"() {
    givenQuarantinedTests(quarantined)

    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName              | tests              | quarantined
    "test-quarantined-failed" | [TestFailedKarate] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
  }

  def "test quarantined auto-retries #testcaseName"() {
    givenQuarantinedTests(quarantined)

    givenFlakyRetryEnabled(true)
    givenFlakyTests(retried)

    // every test retry fails, but the build status is successful
    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                  | tests              | quarantined                                                               | retried
    "test-quarantined-failed-atr" | [TestFailedKarate] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
  }

  def "test quarantined early flakiness detection #testcaseName"() {
    givenQuarantinedTests(quarantined)

    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(known)

    // every test retry fails, but the build status is successful
    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                    | tests              | quarantined                                                               | known
    "test-quarantined-failed-known" | [TestFailedKarate] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
    "test-quarantined-failed-efd"   | [TestFailedKarate] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")] | []
  }

  def "test disabled #testcaseName"() {
    Assumptions.assumeTrue(KarateUtils.isSkippingSupported(KarateUtils.getKarateVersion()))

    givenDisabledTests(disabled)

    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName           | tests              | disabled
    "test-disabled-failed" | [TestFailedKarate] | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
  }

  def "test attempt to fix #testcaseName"() {
    givenQuarantinedTests(quarantined)
    givenDisabledTests(disabled)
    givenAttemptToFixTests(attemptToFix)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                                | success | tests               | attemptToFix                                                               | quarantined                                                                | disabled
    "test-attempt-to-fix-failed"                | false   | [TestFailedKarate]  | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]  | []                                                                         | []
    "test-attempt-to-fix-succeeded"             | true    | [TestSucceedKarate] | [new TestFQN("[org/example/test_succeed] test succeed", "first scenario")] | []                                                                         | []
    "test-attempt-to-fix-quarantined-failed"    | false   | [TestFailedKarate]  | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]  | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]  | []
    "test-attempt-to-fix-quarantined-succeeded" | true    | [TestSucceedKarate] | [new TestFQN("[org/example/test_succeed] test succeed", "first scenario")] | [new TestFQN("[org/example/test_succeed] test succeed", "first scenario")] | []
    "test-attempt-to-fix-disabled-failed"       | false   | [TestFailedKarate]  | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]  | []                                                                         | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
    "test-attempt-to-fix-disabled-succeeded"    | true    | [TestSucceedKarate] | [new TestFQN("[org/example/test_succeed] test succeed", "first scenario")] | []                                                                         | [new TestFQN("[org/example/test_succeed] test succeed", "first scenario")]
  }

  def "test capabilities tagging #testcaseName"() {
    Assumptions.assumeTrue(assumption)

    runTests([TestSucceedOneCaseKarate], true)

    assertCapabilities(capabilities, 5)

    where:
    testcaseName                 | capabilities                      | assumption
    "test-capabilities-base"     | KarateUtils.CAPABILITIES_BASE     | !KarateUtils.isSkippingSupported(KarateUtils.getKarateVersion())
    "test-capabilities-skipping" | KarateUtils.CAPABILITIES_SKIPPING | KarateUtils.isSkippingSupported(KarateUtils.getKarateVersion())
  }

  private void runTests(List<Class<?>> tests, boolean expectSuccess = true) {
    TestEventsHandlerHolder.start()

    DiscoverySelector[] selectors = new DiscoverySelector[tests.size()]
    for (i in 0..<tests.size()) {
      selectors[i] = selectClass(tests[i])
    }

    def launcherReq = LauncherDiscoveryRequestBuilder.request()
    .selectors(selectors)
    .build()

    def launcherConfig = LauncherConfig
    .builder()
    .enableTestEngineAutoRegistration(false)
    .addTestEngines(new JupiterTestEngine())
    .build()

    def launcher = LauncherFactory.create(launcherConfig)
    def listener = new TestResultListener()
    launcher.registerTestExecutionListeners(listener)
    try {
      launcher.execute(launcherReq)

      def failedTests = listener.testsByStatus[TestExecutionResult.Status.FAILED]
      if (expectSuccess) {
        if (failedTests != null && !failedTests.isEmpty()) {
          def failure = new AssertionError("Expected successful execution, the following tests were reported as failed: " + failedTests)
          listener.failures.each { failure.addSuppressed(it) }
          throw failure
        }
      } else {
        if (failedTests == null || failedTests.isEmpty()) {
          throw new AssertionError("Expected a failed execution, got no failed tests")
        }
      }
    } finally {
      TestEventsHandlerHolder.stop()
    }
  }

  @Override
  String instrumentedLibraryName() {
    return "karate"
  }

  @Override
  String instrumentedLibraryVersion() {
    return KarateUtils.getKarateVersion()
  }

  private static final class TestResultListener implements TestExecutionListener {
    private final Map<TestExecutionResult.Status, Collection<org.junit.platform.launcher.TestIdentifier>> testsByStatus = new ConcurrentHashMap<>()
    private final Collection<Throwable> failures = new CopyOnWriteArrayList<>()

    void executionFinished(org.junit.platform.launcher.TestIdentifier testIdentifier, TestExecutionResult testExecutionResult) {
      testsByStatus.computeIfAbsent(testExecutionResult.status, k -> new CopyOnWriteArrayList<>()).add(testIdentifier)
      testExecutionResult.throwable.ifPresent {
        failures.add(it)
      }
    }
  }
}

@IgnoreIf(reason = "Karate does not support Java 24+ yet", value = {
  JavaVirtualMachine.isJavaVersionAtLeast(24)
})
@DisableTestTrace(reason = "avoid self-tracing")
class ContextSwapKarateForkedTest extends KarateForkedTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(LEGACY_CONTEXT_MANAGER_ENABLED, "false")
  }
}
