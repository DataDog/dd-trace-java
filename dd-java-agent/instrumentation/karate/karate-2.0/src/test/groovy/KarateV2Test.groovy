import datadog.trace.api.DisableTestTrace
import datadog.trace.api.civisibility.config.TestFQN
import datadog.trace.api.civisibility.config.TestIdentifier
import datadog.trace.civisibility.CiVisibilityInstrumentationTest
import datadog.trace.instrumentation.karate2.KarateUtils
import datadog.trace.instrumentation.karate2.TestEventsHandlerHolder
import org.example.*
import org.junit.jupiter.engine.JupiterTestEngine
import org.junit.platform.engine.DiscoverySelector
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.core.LauncherConfig
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

import static datadog.trace.api.civisibility.execution.TestStatus.fail
import static datadog.trace.api.civisibility.execution.TestStatus.pass
import static datadog.trace.api.civisibility.execution.TestStatus.skip
import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass

import datadog.trace.api.civisibility.telemetry.tag.RetryReason

@DisableTestTrace(reason = "avoid self-tracing")
class KarateV2ForkedTest extends CiVisibilityInstrumentationTest {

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
    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName            | success | tests
    "test-succeed"          | true    | [TestSucceedKarate]
    "test-succeed-parallel" | true    | [TestSucceedParallelKarate]
    "test-with-setup"       | true    | [TestWithSetupKarate]
    "test-parameterized"    | true    | [TestParameterizedKarate]
    "test-failed"           | false   | [TestFailedKarate]
    "test-fail-expected"    | true    | [TestFailedExpectedKarate]
    "test-fail-unexpected"  | false   | [TestFailedUnexpectedKarate]
    "test-skipped-feature"  | true    | [TestSkippedFeatureKarate]
    "test-retried-after-feature" | true | [TestFailedRetriedAfterFeatureKarate]
  }

  def "test ITR #testcaseName"() {
    givenSkippableTests(skippedTests)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                      | tests                     | skippedTests
    "test-itr-skipping"               | [TestSucceedKarate]       | [new TestIdentifier("[org/example/test_succeed] test succeed", "first scenario", null)]
    "test-itr-skipping-parameterized" | [TestParameterizedKarate] | [
      new TestIdentifier("[org/example/test_parameterized] test parameterized", "first scenario as an outline", '{"param":"\'a\'","value":"aa"}')
    ]
    "test-itr-unskippable"            | [TestUnskippableKarate]   | [
      new TestIdentifier("[org/example/test_unskippable] test unskippable", "first scenario", null)
    ]
  }

  def "test flaky retries #testcaseName"() {
    givenFlakyRetryEnabled(true)
    givenFlakyTests(retriedTests)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName               | success | tests                           | retriedTests
    "test-failed"              | false   | [TestFailedKarate]              | []
    "test-retry-failed"        | false   | [TestFailedKarate]              | [new TestFQN("[org/example/test_failed] test failed", "second scenario")]
    "test-retry-abort-suite"   | false   | [TestFailedAbortSuiteKarate]    | [new TestFQN("[org/example/test_abort_suite] test abort suite", "aborting scenario")]
    "test-failed-then-succeed" | true    | [TestFailedThenSucceedKarate]   | [new TestFQN("[org/example/test_failed_then_succeed] test failed", "flaky scenario")]
    "test-retry-after-scenario-failed" | false | [TestFailedAfterScenarioKarate] | [
      new TestFQN("[org/example/test_after_scenario_failed] test after scenario failed", "after scenario failed")
    ]
    "test-retry-fail-expected" | true | [TestFailedExpectedKarate] | [new TestFQN("[org/example/test_fail_expected] test fail expected", "expected failure")]
    "test-retry-parameterized" | false   | [TestFailedParameterizedKarate] | [
      new TestFQN("[org/example/test_failed_parameterized] test parameterized", "first scenario as an outline")
    ]
  }

  def "test early flakiness detection #testcaseName"() {
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(knownTestsList)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                        | tests                              | knownTestsList
    "test-efd-known-test"               | [TestSucceedOneCaseKarate]         | [new TestFQN("[org/example/test_succeed_one_case] test succeed", "first scenario")]
    "test-efd-known-parameterized-test" | [TestParameterizedKarate]          | [
      new TestFQN("[org/example/test_parameterized] test parameterized", "first scenario as an outline")
    ]
    "test-efd-new-test"                 | [TestSucceedOneCaseKarate]         | []
    "test-efd-new-parameterized-test"   | [TestParameterizedKarate]          | []
    "test-efd-new-slow-test"            | [TestSucceedKarateSlow]            | [] // is executed only twice
    "test-efd-faulty-session-threshold" | [TestParameterizedMoreCasesKarate] | []
    "test-efd-skip-new-test"            | [TestSucceedKarateSkipEfd]         | []
    "test-efd-setup"                    | [TestWithSetupKarate]              | []
    "test-efd-called-feature"           | [TestSucceedCalledFeatureKarate]   | [new TestFQN("[org/example/test_called_feature] test called feature", "caller")]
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
    testcaseName        | testClass                        | firstStatus | secondStatus
    "fail-pass"         | TestFailedThenPassEfdKarate      | fail        | pass
    "pass-fail"         | TestSucceedThenFailEfdKarate     | pass        | fail
    "fail-tag-pass-fail"| TestFailTagPassThenFailEfdKarate | pass        | fail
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

  def "test early flakiness detection fail then abort after step preserves build failure"() {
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

  def "test early flakiness detection fail tag with abortSuiteOnFailure preserves failure"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFailedTagAbortSuiteEfdKarate], false)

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

  def "test suppressed fail-tag EFD retry does not abort the suite"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFailTagRetryDoesNotAbortSuiteKarate])

    then:
    def testSpans = TEST_WRITER.toList().flatten().findAll { it.getTag("span.kind") == "test" }
    def flakyAttempts = testSpans.findAll { it.getTag("test.name") == "flaky fail-tag scenario" }.sort { it.startTime }
    flakyAttempts.collect { it.getTag("test.status") } == [pass, fail]
    testSpans.any {
      it.getTag("test.name") == "scenario after flaky test" && it.getTag("test.status") == pass
    }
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

@DisableTestTrace(reason = "avoid self-tracing")
class ContextSwapKarateV2ForkedTest extends KarateV2ForkedTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(LEGACY_CONTEXT_MANAGER_ENABLED, "false")
  }
}
