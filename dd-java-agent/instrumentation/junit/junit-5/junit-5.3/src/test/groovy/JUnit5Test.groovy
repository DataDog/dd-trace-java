import static datadog.trace.api.civisibility.execution.TestStatus.fail
import static datadog.trace.api.civisibility.execution.TestStatus.pass
import static datadog.trace.api.civisibility.execution.TestStatus.skip
import static org.example.TestTemplateRetryCases.ATTEMPTS_TO_PASS
import static org.junit.platform.engine.TestExecutionResult.Status.ABORTED
import static org.junit.platform.engine.TestExecutionResult.Status.FAILED
import static org.junit.platform.engine.TestExecutionResult.Status.SUCCESSFUL
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass

import datadog.environment.JavaVirtualMachine
import datadog.trace.api.DisableTestTrace
import datadog.trace.api.civisibility.config.TestFQN
import datadog.trace.api.civisibility.config.TestIdentifier
import datadog.trace.api.civisibility.telemetry.tag.RetryReason
import datadog.trace.api.telemetry.LogCollector
import datadog.trace.civisibility.CiVisibilityInstrumentationTest
import datadog.trace.civisibility.config.ExecutionsByDuration
import datadog.trace.civisibility.diff.LineDiff
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils
import datadog.trace.instrumentation.junit5.LegacyJupiterRunner
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.example.TestAssumption
import org.example.TestAssumptionAndSucceed
import org.example.TestAssumptionLegacy
import org.example.TestAssumptionSubclassSlow
import org.example.TestAssumptionThenCleanupFailure
import org.example.TestAutomationExcluded
import org.example.TestError
import org.example.TestFactory
import org.example.TestFailed
import org.example.TestFailedAndSucceed
import org.example.TestFailedAndThenSkip
import org.example.TestFailedAndThenSucceed
import org.example.TestFailedFactory
import org.example.TestFailedParameterized
import org.example.TestFailedSuiteSetup
import org.example.TestFailedSuiteTearDown
import org.example.TestFailedTemplate
import org.example.TestFailedThenSucceed
import org.example.TestFailedVerySlow
import org.example.TestInheritance
import org.example.TestParameterized
import org.example.TestRepeated
import org.example.TestRetryEngine
import org.example.TestSkipped
import org.example.TestSkippedClass
import org.example.TestSkippedNested
import org.example.TestSucceed
import org.example.TestSucceedAndSkipped
import org.example.TestSucceedAndThenFail
import org.example.TestSucceedExpectedException
import org.example.TestSucceedNested
import org.example.TestSucceedSkipEfd
import org.example.TestSucceedSlow
import org.example.TestSucceedUnskippable
import org.example.TestSucceedUnskippableSuite
import org.example.TestSucceedVerySlow
import org.example.TestSucceedWithCategories
import org.example.TestSucceedWithReportEntry
import org.example.TestSuiteSetUpAssumption
import org.example.TestTemplate
import org.example.TestTemplateRetryCases
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.engine.JupiterTestEngine
import org.junit.platform.engine.DiscoverySelector
import org.junit.platform.engine.TestEngine
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.reporting.ReportEntry
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.core.LauncherConfig
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import spock.lang.IgnoreIf

@IgnoreIf(reason = """
Oracle JDK 1.8 did not merge the fix in JDK-8058322, leading to the JVM failing to correctly 
extract method parameters without args, when the code is compiled on a later JDK (targeting 8). 
This can manifest when creating mocks.
""", value = {
  JavaVirtualMachine.isOracleJDK8()
})
@DisableTestTrace(reason = "avoid self-tracing")
class JUnit5Test extends CiVisibilityInstrumentationTest {

  def "does not report a session when no tests are discovered"() {
    when:
    runTests([])

    then:
    TEST_WRITER.size() == 0
  }

  def "test automation exclusions preserve a blocking failure and execute once"() {
    given:
    TestAutomationExcluded.executions = 0
    def id = new TestFQN("org.example.TestAutomationExcluded", "protected_failure")
    givenDisabledTests([id])
    givenQuarantinedTests([id])
    givenAttemptToFixTests([id])
    givenFlakyRetryEnabled(true)
    givenFlakyTests([id])
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestAutomationExcluded], false)

    then:
    TestAutomationExcluded.executions == 1
    def testSpan = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "protected_failure" }
    testSpan != null
    testSpan.getTag("test.test_management.no_auto_retry") == true
    testSpan.getTag("test.test_management.prevent_failure_suppression") == true
    testSpan.getTag("test.test_management.is_test_disabled") == true
    testSpan.getTag("test.test_management.is_quarantined") == true
    testSpan.getTag("test.test_management.is_attempt_to_fix") == true
    testSpan.getTag("test.test_management.attempt_to_fix_passed") == null
  }

  def "test #testcaseName"() {
    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                                         | success | tests
    "test-succeed"                                       | true    | [TestSucceed]
    "test-inheritance"                                   | true    | [TestInheritance]
    "test-parameterized${version()}"                     | true    | [TestParameterized]
    "test-repeated"                                      | true    | [TestRepeated]
    "test-template"                                      | true    | [TestTemplate]
    "test-factory"                                       | true    | [TestFactory]
    "test-failed"                                        | false   | [TestFailed]
    "test-error"                                         | false   | [TestError]
    "test-skipped"                                       | true    | [TestSkipped]
    "test-skipped-class"                                 | true    | [TestSkippedClass]
    "test-assumption-failed"                             | true    | [TestAssumption]
    "test-assumption-failed-legacy"                      | true    | [TestAssumptionLegacy]
    "test-succeed-and-skipped"                           | true    | [TestSucceedAndSkipped]
    "test-succeed-and-failed"                            | false   | [TestFailedAndSucceed]
    "test-suite-teardown-failed"                         | false   | [TestFailedSuiteTearDown]
    "test-suite-setup-failed"                            | false   | [TestFailedSuiteSetup]
    "test-categories"                                    | true    | [TestSucceedWithCategories]
    "test-suite-setup-assumption-failed"                 | true    | [TestSuiteSetUpAssumption]
    "test-suite-setup-assumption-failed-multi-test-case" | true    | [TestAssumptionAndSucceed]
    "test-succeed-multiple-suites"                       | true    | [TestSucceed, TestSucceedAndSkipped]
    "test-succeed-and-failed-multiple-suites"            | false   | [TestSucceed, TestFailedAndSucceed]
    "test-succeed-nested-suites"                         | true    | [TestSucceedNested]
    "test-skipped-nested-suites"                         | true    | [TestSkippedNested]
  }

  def "test ITR #testcaseName"() {
    givenSkippableTests(skippedTests)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                                 | tests                         | skippedTests
    "test-itr-skipping"                          | [TestFailedAndSucceed]        | [
      new TestIdentifier("org.example.TestFailedAndSucceed", "test_another_succeed", null),
      new TestIdentifier("org.example.TestFailedAndSucceed", "test_failed", null)
    ]
    "test-itr-skipping-parametrized${version()}" | [TestParameterized]           | [
      new TestIdentifier("org.example.TestParameterized", "test_parameterized", '{"metadata":{"test_name":"[1] 0, 0, 0, some:\\\"parameter\\\""}}')
    ]
    "test-itr-unskippable"                       | [TestSucceedUnskippable]      | [new TestIdentifier("org.example.TestSucceedUnskippable", "test_succeed", null)]
    "test-itr-unskippable-suite"                 | [TestSucceedUnskippableSuite] | [new TestIdentifier("org.example.TestSucceedUnskippableSuite", "test_succeed", null)]
    "test-itr-unskippable-not-skipped"           | [TestSucceedUnskippable]      | []
  }

  def "test flaky retries #testcaseName"() {
    givenFlakyRetryEnabled(true)
    givenFlakyTests(retriedTests)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                             | success | tests                          | retriedTests
    "test-failed"                            | false   | [TestFailed]                   | []
    "test-retry-failed"                      | false   | [TestFailed]                   | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-failed-then-succeed"               | true    | [TestFailedThenSucceed]        | [new TestFQN("org.example.TestFailedThenSucceed", "test_failed_then_succeed")]
    "test-retry-template"                    | false   | [TestFailedTemplate]           | [new TestFQN("org.example.TestFailedTemplate", "test_template")]
    "test-retry-factory"                     | false   | [TestFailedFactory]            | [new TestFQN("org.example.TestFailedFactory", "test_factory")]
    "test-assumption-is-not-retried"         | true    | [TestAssumption]               | [new TestFQN("org.example.TestAssumption", "test_fail_assumption")]
    "test-skipped-is-not-retried"            | true    | [TestSkipped]                  | [new TestFQN("org.example.TestSkipped", "test_skipped")]
    "test-retry-parameterized${version()}"   | false   | [TestFailedParameterized]      | [new TestFQN("org.example.TestFailedParameterized", "test_failed_parameterized")]
    "test-expected-exception-is-not-retried" | true    | [TestSucceedExpectedException] | [new TestFQN("org.example.TestSucceedExpectedException", "test_succeed")]
  }

  def "test early flakiness detection #testcaseName"() {
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(knownTestsList)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                                    | success | tests                  | knownTestsList
    "test-efd-known-test"                           | true    | [TestSucceed]          | [new TestFQN("org.example.TestSucceed", "test_succeed")]
    "test-efd-known-parameterized-test${version()}" | true    | [TestParameterized]    | [new TestFQN("org.example.TestParameterized", "test_parameterized")]
    "test-efd-new-test"                             | true    | [TestSucceed]          | []
    "test-efd-new-parameterized-test${version()}"   | true    | [TestParameterized]    | []
    "test-efd-known-tests-and-new-test"             | false   | [TestFailedAndSucceed] | [
      new TestFQN("org.example.TestFailedAndSucceed", "test_failed"),
      new TestFQN("org.example.TestFailedAndSucceed", "test_succeed")
    ]
    "test-efd-new-slow-test"                        | true    | [TestSucceedSlow]      | [] // is executed only twice
    "test-efd-new-very-slow-test"                   | true    | [TestSucceedVerySlow]  | [] // is executed only once
    "test-efd-faulty-session-threshold"             | false   | [TestFailedAndSucceed] | []
    "test-efd-skip-new-test"                        | true    | [TestSucceedSkipEfd]   | []
  }

  def "test early flakiness detection mixed outcomes suppress failure and pass build (#testcaseName)"() {
    given:
    TestFailedAndThenSucceed.EXECUTIONS = 0
    TestSucceedAndThenFail.EXECUTIONS = 0
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([testClass], true)

    then:
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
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
    testcaseName | testClass              | firstStatus | secondStatus
    "fail-pass"  | TestFailedAndThenSucceed | fail        | pass
    "pass-fail"  | TestSucceedAndThenFail | pass        | fail
  }

  def "test early flakiness detection very slow failing test runs once and fails build"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestFailedVerySlow], false)

    then:
    listener.testsByStatus[FAILED].count { it.test } == 1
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

  def "test early flakiness detection fail then skip preserves build failure"() {
    given:
    TestFailedAndThenSkip.EXECUTIONS = 0
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestFailedAndThenSkip], false)

    then:
    listener.testsByStatus[FAILED].count { it.test } == 1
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

  def "test early flakiness detection slow prepare does not prevent suppressing fast failing test"() {
    given:
    def engine = TestRetryEngine.withSlowPrepareFailThenPass("2.0.0", 2100L)
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 2
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
    listener.testsByStatus[ABORTED].count { it.test } == 1
    listener.testsByStatus[SUCCESSFUL].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 2
    testSpans[0].getTag("test.status") == fail
    testSpans[0].getTag("test.failure_suppressed") == true
    testSpans[1].getTag("test.status") == pass
    testSpans[1].getTag("test.final_status") == pass

    cleanup:
    engine?.close()
  }

  def "test early flakiness detection slow TestAbortedException subclass stays aborted"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestAssumptionSubclassSlow], true)

    then:
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
    listener.testsByStatus[ABORTED].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 1
    testSpans[0].getTag("test.status") == skip
    testSpans[0].getTag("test.final_status") == skip
  }

  def "test early flakiness detection cleanup failure after assumption is not masked"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestAssumptionThenCleanupFailure], false)

    then:
    listener.testsByStatus[FAILED].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 3
    testSpans.every { it.getTag("test.status") == fail }
    testSpans[0..1].every { it.getTag("test.failure_suppressed") == true }
    testSpans[2].getTag("test.failure_suppressed") == null
    testSpans[2].getTag("test.final_status") == fail
    testSpans[2].getTag("test.has_failed_all_retries") == true
  }

  def "test early flakiness detection OpenTest4J collector exact legacy assumption stays skipped"() {
    given:
    def engine = TestRetryEngine.withLegacyAssumptionExactSkip("2.0.0")
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 1
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
    listener.testsByStatus[ABORTED].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 1
    testSpans[0].getTag("test.status") == skip
    testSpans[0].getTag("test.final_status") == skip
    testSpans[0].getTag("test.failure_suppressed") == null

    cleanup:
    engine?.close()
  }

  def "test early flakiness detection OpenTest4J collector exact legacy assumption followed by cleanup failure stays failed"() {
    given:
    def engine = TestRetryEngine.withLegacyAssumptionThenCleanupFailure("2.0.0")
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], false, engine)

    then:
    engine.executions == 3
    listener.testsByStatus[FAILED].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 3
    testSpans.every { it.getTag("test.status") == fail }
    testSpans[0..1].every { it.getTag("test.failure_suppressed") == true }
    testSpans[2].getTag("test.failure_suppressed") == null
    testSpans[2].getTag("test.final_status") == fail
    testSpans[2].getTag("test.has_failed_all_retries") == true

    cleanup:
    engine?.close()
  }

  def "test early flakiness detection slow TestAbortedException classified as failure by custom engine fails build"() {
    given:
    def engine = TestRetryEngine.withTestAbortedClassifiedAsFailure("2.0.0", 100L)
    givenEarlyFlakinessDetectionEnabled(true)
    givenEarlyFlakinessDetectionExecutionsByDuration([new ExecutionsByDuration(50L, 3)])
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], false, engine)

    then:
    engine.executions == 1
    listener.testsByStatus[FAILED].count { it.test } == 1
    listener.testsByStatus[ABORTED] == null || listener.testsByStatus[ABORTED].isEmpty()
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 1
    testSpans[0].getTag("test.status") == fail
    testSpans[0].getTag("test.failure_suppressed") == null
    testSpans[0].getTag("test.final_status") == fail

    cleanup:
    engine?.close()
  }

  def "test quarantined TestAbortedException classified as failure by custom engine records suppressed failure"() {
    given:
    def engine = TestRetryEngine.withTestAbortedClassifiedAsFailure("2.0.0", 0L)
    givenQuarantinedTests([new TestFQN(TestRetryEngine.name, "test")])

    when:
    def listener = runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 1
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
    listener.testsByStatus[ABORTED].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 1
    testSpans[0].getTag("test.status") == fail
    testSpans[0].getTag("test.failure_suppressed") == true
    testSpans[0].getTag("test.final_status") == pass

    cleanup:
    engine?.close()
  }

  def "test early flakiness detection OpenTest4J collector FAILED legacy assumption subclass stays failed"() {
    given:
    def engine = TestRetryEngine.withLegacyAssumptionSubclassFailure("2.0.0")
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], false, engine)

    then:
    engine.executions == 3
    listener.testsByStatus[FAILED].count { it.test } == 1
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 3
    testSpans.every { it.getTag("test.status") == fail }
    testSpans[0..1].every { it.getTag("test.failure_suppressed") == true }
    testSpans[2].getTag("test.failure_suppressed") == null
    testSpans[2].getTag("test.final_status") == fail
    testSpans[2].getTag("test.has_failed_all_retries") == true

    cleanup:
    engine?.close()
  }

  def "test impacted tests detection #testcaseName"() {
    givenImpactedTestsDetectionEnabled(true)
    givenDiff(prDiff)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName            | tests         | prDiff
    "test-succeed"          | [TestSucceed] | LineDiff.EMPTY
    "test-succeed"          | [TestSucceed] | new LineDiff([(DUMMY_SOURCE_PATH): lines()])
    "test-succeed-impacted" | [TestSucceed] | new LineDiff([(DUMMY_SOURCE_PATH): lines(DUMMY_TEST_METHOD_START)])
  }

  def "test quarantined #testcaseName"() {
    givenQuarantinedTests(quarantined)

    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                                        | tests                     | quarantined
    "test-quarantined-failed"                           | [TestFailed]              | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-quarantined-failed-parameterized${version()}" | [TestFailedParameterized] | [new TestFQN("org.example.TestFailedParameterized", "test_failed_parameterized")]
  }

  def "test quarantined auto-retries #testcaseName"() {
    givenQuarantinedTests(quarantined)

    givenFlakyRetryEnabled(true)
    givenFlakyTests(retried)

    // every test retry fails, but the build status is successful
    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                  | tests        | quarantined                                            | retried
    "test-quarantined-failed-atr" | [TestFailed] | [new TestFQN("org.example.TestFailed", "test_failed")] | [new TestFQN("org.example.TestFailed", "test_failed")]
  }

  def "test quarantined early flakiness detection #testcaseName"() {
    givenQuarantinedTests(quarantined)

    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(known)

    // every retry fails, but the build status is successful
    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                    | tests        | quarantined                                            | known
    "test-quarantined-failed-known" | [TestFailed] | [new TestFQN("org.example.TestFailed", "test_failed")] | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-quarantined-failed-efd"   | [TestFailed] | [new TestFQN("org.example.TestFailed", "test_failed")] | []
  }

  def "test disabled #testcaseName"() {
    givenDisabledTests(disabled)

    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                                     | tests                     | disabled
    "test-disabled-failed"                           | [TestFailed]              | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-disabled-failed-parameterized${version()}" | [TestFailedParameterized] | [new TestFQN("org.example.TestFailedParameterized", "test_failed_parameterized")]
  }

  def "test attempt to fix #testcaseName"() {
    givenQuarantinedTests(quarantined)
    givenDisabledTests(disabled)
    givenAttemptToFixTests(attemptToFix)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                                | success | tests         | attemptToFix                                             | quarantined                                              | disabled
    "test-attempt-to-fix-failed"                | false   | [TestFailed]  | [new TestFQN("org.example.TestFailed", "test_failed")]   | []                                                       | []
    "test-attempt-to-fix-succeeded"             | true    | [TestSucceed] | [new TestFQN("org.example.TestSucceed", "test_succeed")] | []                                                       | []
    "test-attempt-to-fix-quarantined-failed"    | false   | [TestFailed]  | [new TestFQN("org.example.TestFailed", "test_failed")]   | [new TestFQN("org.example.TestFailed", "test_failed")]   | []
    "test-attempt-to-fix-quarantined-succeeded" | true    | [TestSucceed] | [new TestFQN("org.example.TestSucceed", "test_succeed")] | [new TestFQN("org.example.TestSucceed", "test_succeed")] | []
    "test-attempt-to-fix-disabled-failed"       | false   | [TestFailed]  | [new TestFQN("org.example.TestFailed", "test_failed")]   | []                                                       | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-attempt-to-fix-disabled-succeeded"    | true    | [TestSucceed] | [new TestFQN("org.example.TestSucceed", "test_succeed")] | []                                                       | [new TestFQN("org.example.TestSucceed", "test_succeed")]
  }

  def "forwards report entries to the launcher listeners"() {
    when:
    def listener = runTests([TestSucceedWithReportEntry])

    then:
    listener.reportEntries*.keyValuePairs == [["key": "value"]]
    listener.dynamicTests.isEmpty()
  }

  def "legacy Jupiter retries method, template and dynamic leaves on platform #platform"() {
    given:
    givenFlakyJupiterRetryCases()

    when:
    LegacyJupiterRunner.execute(platform)

    then:
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "parameterized" }
    spans.size() == ATTEMPTS_TO_PASS
    spans*.getTag("test.parameters") == ['{"metadata":{"test_name":"label-1"}}'] * ATTEMPTS_TO_PASS

    where:
    platform << System.getProperty("legacy.junit.platform.versions").split(",")
  }

  def "Jupiter retries preserve the original template display name"() {
    given:
    givenFlakyJupiterRetryCases()

    when:
    def listener = runTests([TestTemplateRetryCases])

    then:
    TestTemplateRetryCases.templateExecutions == ATTEMPTS_TO_PASS
    TestTemplateRetryCases.displayNameCalls == 1
    listener.dynamicTests.findAll { it.test && it.uniqueId.contains("test-template-invocation") }*.displayName == ["label-1"] * ATTEMPTS_TO_PASS
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "parameterized" }
    spans*.getTag("test.parameters") == ['{"metadata":{"test_name":"label-1"}}'] * ATTEMPTS_TO_PASS

    cleanup:
    TestTemplateRetryCases.methodExecutions = 0
    TestTemplateRetryCases.templateExecutions = 0
    TestTemplateRetryCases.dynamicExecutions = 0
    TestTemplateRetryCases.displayNameCalls = 0
  }

  private void givenFlakyJupiterRetryCases() {
    givenFlakyRetryEnabled(true)
    givenFlakyTests(["ordinary", "parameterized", "factory"].collect { new TestFQN(TestTemplateRetryCases.name, it) })
  }

  def "an unsupported engine executes once with #policy, quarantine #quarantined, failing #failing, without tag pollution, and emits telemetry once"() {
    given:
    LogCollector.get().drain()
    def engine = new TestRetryEngine("custom-unsupported", "1.2.3", failing ? Integer.MAX_VALUE : 0)
    def id = new TestFQN(TestRetryEngine.name, "test")
    if (quarantined) {
      givenQuarantinedTests([id])
    }
    if (policy == "auto retry") {
      givenFlakyRetryEnabled(true)
      givenFlakyTests([id])
    } else if (policy == "early flake detection") {
      givenEarlyFlakinessDetectionEnabled(true)
      givenKnownTests([])
    } else if (policy == "attempt to fix") {
      givenAttemptToFixTests([id])
    }

    when:
    def listener = runTests([TestRetryEngine], status != FAILED, engine)

    then:
    engine.executions == 1
    listener.dynamicTests.isEmpty()
    listener.testsByStatus[status].count { it.test } == 1
    def span = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "test" }
    span != null
    span.getTag("test.status") == (failing ? fail : pass)
    span.getTag("test.final_status") == (status == FAILED ? fail : pass)
    span.getTag("test.failure_suppressed") == (status == ABORTED ? true : null)
    span.getTag("test.test_management.attempt_to_fix_passed") == null
    span.getTag("test.test_management.no_auto_retry") == null
    span.getTag("test.traits") == null

    def telemetryLogs = LogCollector.get().drain().findAll { it.tags != null && it.tags.contains("test_engine:custom-unsupported") }
    telemetryLogs.size() == 1
    telemetryLogs[0].logLevel == "WARN"
    telemetryLogs[0].message.contains("custom-unsupported")
    telemetryLogs[0].message.contains("version=1.2.3")
    telemetryLogs[0].tags.contains("test_framework:custom-unsupported")
    telemetryLogs[0].tags.contains("test_framework_version:1.2.3")
    telemetryLogs[0].tags.contains("retry_unsupported_reason:descriptor_copy_unsupported")

    cleanup:
    LogCollector.get().drain()

    where:
    policy                  | quarantined | failing | status
    "quarantine only"       | true        | true    | ABORTED
    "auto retry"            | true        | true    | ABORTED
    "auto retry"            | false       | true    | FAILED
    "early flake detection" | true        | true    | ABORTED
    "early flake detection" | false       | true    | FAILED
    "attempt to fix"        | true        | true    | ABORTED
    "attempt to fix"        | false       | true    | FAILED
    "attempt to fix"        | false       | false   | SUCCESSFUL
  }

  def "a registered factory that fails to build a snapshot degrades cleanly with #policy and quarantine #quarantined"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailingFactory("2.0.0", Integer.MAX_VALUE)
    def id = new TestFQN(TestRetryEngine.name, "test")
    if (policy == "auto retry") {
      givenFlakyRetryEnabled(true)
      givenFlakyTests([id])
    } else if (policy == "early flake detection") {
      givenEarlyFlakinessDetectionEnabled(true)
      givenKnownTests([])
    }
    if (quarantined) {
      givenQuarantinedTests([id])
    }

    when:
    def listener = runTests([TestRetryEngine], quarantined, engine)

    then:
    engine.executions == 1
    listener.dynamicTests.isEmpty()
    listener.testsByStatus[status].count { it.test } == 1
    def span = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "test" }
    span.getTag("test.status") == fail
    span.getTag("test.final_status") == (quarantined ? pass : fail)
    span.getTag("test.failure_suppressed") == (quarantined ? true : null)
    span.getTag("test.test_management.no_auto_retry") == null

    def telemetryLogs = LogCollector.get().drain().findAll { it.tags != null && it.tags.contains("test_engine:${engine.id}") }
    telemetryLogs.size() == 1
    telemetryLogs[0].tags.contains("retry_unsupported_reason:descriptor_copy_unsupported")

    cleanup:
    engine?.close()
    LogCollector.get().drain()

    where:
    policy                  | quarantined | status
    "auto retry"            | false       | FAILED
    "auto retry"            | true        | ABORTED
    "early flake detection" | false       | FAILED
    "early flake detection" | true        | ABORTED
  }

  def "regular policy does not capture a retry descriptor snapshot"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailingRetryFactory("2.0.0", 0)

    when:
    runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 1
    engine.canCopyCalls.get() == 1
    engine.copyCalls.get() == 0

    cleanup:
    engine?.close()
    LogCollector.get().drain()
  }

  def "a registered factory that fails to build a snapshot caches the failure across tests in the session"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailingFactory("2.0.0", Integer.MAX_VALUE, 2)
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestRetryEngine], false, engine)

    then:
    engine.executions == 2
    engine.copyCalls.get() == 1

    cleanup:
    engine?.close()
    LogCollector.get().drain()
  }

  def "a failing snapshot on an EFD-eligible test does not consume EFD allowance for subsequent supported tests"() {
    given:
    LogCollector.get().drain()
    // lowerLimit=1 with knownTests=[] grants exactly 2 EFD slots; if the failing-snapshot leaf
    // consumed a slot, the second supported leaf would exceed the threshold and skip EFD retries.
    def engine = TestRetryEngine.withFailingSnapshotThenSupportedLeaves("2.0.0", 2)
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestRetryEngine], true, engine)

    then:
    engine.failingSnapshotExecutions == 1
    engine.supportedLeafExecutions == 6

    cleanup:
    engine?.close()
    LogCollector.get().drain()
  }

  def "mid-loop retry descriptor failure reports leaf failures without aborting sibling tests (#quarantined)"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailingRetryFactory("2.0.0", Integer.MAX_VALUE, 2)
    def ids = [
      new TestFQN(TestRetryEngine.name, "test0"),
      new TestFQN(TestRetryEngine.name, "test1")
    ]
    givenFlakyRetryEnabled(true)
    givenFlakyTests(ids)
    if (quarantined) {
      givenQuarantinedTests(ids)
    }

    when:
    def listener = runTests([TestRetryEngine], quarantined, engine)

    then:
    engine.executions == 2
    listener.dynamicTests.isEmpty()
    if (quarantined) {
      listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
      listener.testsByStatus[ABORTED].count { it.test } == 2
    } else {
      listener.testsByStatus[FAILED].count { it.test } == 2
      listener.testsByStatus[FAILED].count { it.container } == 0
      listener.testsByStatus[ABORTED] == null || listener.testsByStatus[ABORTED].isEmpty()
    }
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") in ["test0", "test1"] }
    spans.size() == 2
    spans.every { it.getTag("test.status") == fail }
    spans.every { it.getTag("test.final_status") == (quarantined ? pass : fail) }
    spans.every { it.getTag("test.failure_suppressed") == (quarantined ? true : null) }

    cleanup:
    engine?.close()
    LogCollector.get().drain()

    where:
    quarantined << [false, true]
  }

  def "later-attempt retry preflight failure finalizes tracker and preserves retry metadata (#quarantined)"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailingLaterRetryFactory("2.0.0", Integer.MAX_VALUE)
    def id = new TestFQN(TestRetryEngine.name, "test")
    givenFlakyRetryEnabled(true)
    givenFlakyTests([id])
    if (quarantined) {
      givenQuarantinedTests([id])
    }

    when:
    def listener = runTests([TestRetryEngine], quarantined, engine)

    then:
    engine.executions == 2
    listener.dynamicTests.size() == 1
    if (quarantined) {
      listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
      listener.testsByStatus[ABORTED].count { it.test } == 2
    } else {
      listener.testsByStatus[FAILED].count { it.test } == 1
      listener.testsByStatus[FAILED].count { it.container } == 0
      listener.testsByStatus[ABORTED].count { it.test } == 1
    }
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "test" }
    spans.size() == 2
    def initialSpan = spans.find { it.getTag("test.is_retry") == null }
    def retrySpan = spans.find { it.getTag("test.is_retry") == true }
    initialSpan != null
    initialSpan.getTag("test.status") == fail
    initialSpan.getTag("test.failure_suppressed") == true
    initialSpan.getTag("test.final_status") == null
    retrySpan != null
    retrySpan.getTag("test.status") == fail
    retrySpan.getTag("test.retry_reason") == RetryReason.atr
    retrySpan.getTag("test.failure_suppressed") == (quarantined ? true : null)
    retrySpan.getTag("test.final_status") == (quarantined ? pass : fail)
    retrySpan.getTag("test.has_failed_all_retries") == true

    cleanup:
    engine?.close()
    LogCollector.get().drain()

    where:
    quarantined << [false, true]
  }

  def "non-suppressing policy (#policy) retry preflight failure finalizes tracker on #stage attempt (failing=#failing)"() {
    given:
    LogCollector.get().drain()
    def failCount = failing ? Integer.MAX_VALUE : 0
    def engine = stage == "initial"
    ? TestRetryEngine.withFailingRetryFactory("2.0.0", failCount)
    : TestRetryEngine.withFailingLaterRetryFactory("2.0.0", failCount)
    def id = new TestFQN(TestRetryEngine.name, "test")
    if (policy == "early flake detection") {
      givenEarlyFlakinessDetectionEnabled(true)
      givenKnownTests([])
    } else if (policy == "attempt to fix") {
      givenAttemptToFixTests([id])
    }

    when:
    def listener = runTests([TestRetryEngine], !failing, engine)

    then:
    def expectedExecutions = stage == "initial" ? 1 : 2
    def expectedStatus = failing ? fail : pass
    engine.executions == expectedExecutions
    listener.dynamicTests.size() == expectedExecutions - 1
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "test" }
    spans.size() == expectedExecutions
    if (stage == "initial") {
      spans[0].getTag("test.status") == expectedStatus
      spans[0].getTag("test.final_status") == expectedStatus
      spans[0].getTag("test.is_retry") == null
      spans[0].getTag("test.test_management.attempt_to_fix_passed") == null
    } else {
      def initialSpan = spans.find { it.getTag("test.is_retry") == null }
      def retrySpan = spans.find { it.getTag("test.is_retry") == true }
      initialSpan != null
      initialSpan.getTag("test.status") == expectedStatus
      initialSpan.getTag("test.final_status") == null
      retrySpan != null
      retrySpan.getTag("test.status") == expectedStatus
      retrySpan.getTag("test.retry_reason") == expectedReason
      retrySpan.getTag("test.final_status") == expectedStatus
      retrySpan.getTag("test.has_failed_all_retries") == (failing ? true : null)
      retrySpan.getTag("test.test_management.attempt_to_fix_passed") == null
    }

    cleanup:
    engine?.close()
    LogCollector.get().drain()

    where:
    policy                  | stage     | failing | expectedReason
    "early flake detection" | "initial" | false   | null
    "early flake detection" | "initial" | true    | null
    "early flake detection" | "later"   | false   | RetryReason.efd
    "early flake detection" | "later"   | true    | RetryReason.efd
    "attempt to fix"        | "initial" | false   | null
    "attempt to fix"        | "later"   | false   | RetryReason.attemptToFix
  }

  def "later-attempt retry preflight failure preserves EFD failure suppression after a prior pass"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailingLaterRetryFactoryPassThenFail("2.0.0", 1)
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 2
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "test" }
    spans.size() == 2
    def initialSpan = spans.find { it.getTag("test.is_retry") == null }
    def retrySpan = spans.find { it.getTag("test.is_retry") == true }
    initialSpan.getTag("test.status") == pass
    initialSpan.getTag("test.final_status") == null
    retrySpan.getTag("test.status") == fail
    retrySpan.getTag("test.retry_reason") == RetryReason.efd
    retrySpan.getTag("test.failure_suppressed") == true
    retrySpan.getTag("test.final_status") == pass
    retrySpan.getTag("test.has_failed_all_retries") == null

    cleanup:
    engine?.close()
    LogCollector.get().drain()
  }

  def "engine-defined JUnit Platform abort stays aborted under EFD"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withCustomEngineAbort("2.0.0")
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 1
    listener.testsByStatus[FAILED] == null || listener.testsByStatus[FAILED].isEmpty()
    listener.testsByStatus[ABORTED].count { it.test } == 1
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "test" }
    spans.size() == 1
    spans[0].getTag("test.status") == skip
    spans[0].getTag("test.final_status") == skip
    spans[0].getTag("test.failure_suppressed") == null

    cleanup:
    engine?.close()
    LogCollector.get().drain()
  }

  def "fail followed by engine-defined JUnit Platform abort propagates failure under EFD"() {
    given:
    LogCollector.get().drain()
    def engine = TestRetryEngine.withFailThenCustomEngineAbort("2.0.0")
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    def listener = runTests([TestRetryEngine], false, engine)

    then:
    engine.executions == 2
    listener.testsByStatus[FAILED].count { it.test } == 1
    listener.testsByStatus[ABORTED].count { it.test } == 1
    def spans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "test" }.sort { it.startTime }
    spans.size() == 2
    spans[0].getTag("test.status") == fail
    spans[0].getTag("test.failure_suppressed") == true
    spans[0].getTag("test.final_status") == null
    spans[1].getTag("test.status") == skip
    spans[1].getTag("test.retry_reason") == RetryReason.efd
    spans[1].getTag("test.failure_suppressed") == null
    spans[1].getTag("test.final_status") == fail

    cleanup:
    engine?.close()
    LogCollector.get().drain()
  }

  def "an unsupported engine preserves disabled skip behavior without NoAutoRetry interference"() {
    given:
    LogCollector.get().drain()
    def engine = new TestRetryEngine("custom-unsupported-skip", "1.0.0", Integer.MAX_VALUE)
    def id = new TestFQN(TestRetryEngine.name, "test")
    givenDisabledTests([id])

    when:
    runTests([TestRetryEngine], true, engine)

    then:
    engine.executions == 0
    def span = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "test" }
    span != null
    span.getTag("test.status") == skip
    span.getTag("test.test_management.no_auto_retry") == null

    cleanup:
    LogCollector.get().drain()
  }

  def "test capabilities tagging #testcaseName"() {
    setup:
    Assumptions.assumeTrue(!JUnitPlatformUtils.isJunitTestOrderingSupported(instrumentedLibraryVersion()))
    runTests([TestSucceed], true)

    expect:
    assertCapabilities(JUnitPlatformUtils.JUNIT_CAPABILITIES_BASE, 4)
  }

  protected TestResultListener runTests(List<Class<?>> tests, boolean expectSuccess = true, TestEngine engine = new JupiterTestEngine()) {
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
    .addTestEngines(engine)
    .build()

    def launcher = LauncherFactory.create(launcherConfig)
    def listener = new TestResultListener()
    launcher.registerTestExecutionListeners(listener)
    try {
      launcher.execute(launcherReq)

      def failedTests = listener.testsByStatus[FAILED]
      if (expectSuccess) {
        if (failedTests != null && !failedTests.isEmpty()) {
          throw new AssertionError("Expected successful execution, the following tests were reported as failed: " + failedTests)
        }
      } else {
        if (failedTests == null || failedTests.isEmpty()) {
          throw new AssertionError("Expected a failed execution, got no failed tests")
        }
      }
      return listener
    } finally {
      TestEventsHandlerHolder.stop()
    }
  }

  private static String version() {
    def version = JupiterTestEngine.package.getImplementationVersion()
    return version.startsWith("6") ? "-6" : ""
  }

  @Override
  String instrumentedLibraryName() {
    return "junit5"
  }

  @Override
  String instrumentedLibraryVersion() {
    return JupiterTestEngine.getPackage().getImplementationVersion()
  }

  private static final class TestResultListener implements TestExecutionListener {
    private final Map<TestExecutionResult.Status, Collection<org.junit.platform.launcher.TestIdentifier>> testsByStatus = new ConcurrentHashMap<>()
    private final Collection<ReportEntry> reportEntries = new CopyOnWriteArrayList<>()
    private final Collection<org.junit.platform.launcher.TestIdentifier> dynamicTests = new CopyOnWriteArrayList<>()

    void reportingEntryPublished(org.junit.platform.launcher.TestIdentifier testIdentifier, ReportEntry entry) {
      reportEntries.add(entry)
    }

    void dynamicTestRegistered(org.junit.platform.launcher.TestIdentifier testIdentifier) {
      dynamicTests.add(testIdentifier)
    }

    void executionFinished(org.junit.platform.launcher.TestIdentifier testIdentifier, TestExecutionResult testExecutionResult) {
      testsByStatus.computeIfAbsent(testExecutionResult.status, k -> new CopyOnWriteArrayList<>()).add(testIdentifier)
    }
  }
}
