import static datadog.trace.api.civisibility.execution.TestStatus.fail
import static datadog.trace.api.civisibility.execution.TestStatus.pass
import static datadog.trace.api.civisibility.execution.TestStatus.skip

import datadog.trace.api.civisibility.config.TestFQN
import datadog.trace.api.civisibility.config.TestIdentifier
import datadog.trace.api.civisibility.telemetry.tag.RetryReason
import datadog.trace.civisibility.CiVisibilityInstrumentationTest
import datadog.trace.civisibility.config.ExecutionsByDuration
import datadog.trace.civisibility.diff.LineDiff
import datadog.trace.instrumentation.scalatest.ScalatestUtils
import java.util.concurrent.TimeUnit
import org.example.TestFailedThenCancelEfd
import org.example.TestFailedThenSucceedEfd
import org.example.TestFailed
import org.example.TestAutomationExcluded
import org.example.TestAutomationNoRetry
import org.example.TestAutomationPreventSuppression
import org.example.TestAutomationRetryEligibility
import org.example.TestFailedParameterized
import org.example.TestFailedSuite
import org.example.TestFailedThenSucceed
import org.example.TestFailedVerySlow
import org.example.TestIgnored
import org.example.TestIgnoredAsync
import org.example.TestIgnoredCanceled
import org.example.TestIgnoredPending
import org.example.TestConcurrentSuitePassThenFailEfd
import org.example.TestParallelFailedThenSucceed
import org.example.TestParallelSucceed
import org.example.TestRepeatedSuitePassThenFailEfd
import org.example.TestSucceed
import org.example.TestSucceedFlatSpec
import org.example.TestSucceedMoreCases
import org.example.TestSucceedParameterized
import org.example.TestSucceedSkipEfd
import org.example.TestSucceedSlow
import org.example.TestSucceedThenFailEfd
import org.example.TestSucceedUnskippable
import org.scalatest.tools.Framework
import org.scalatest.tools.Runner
import sbt.testing.Event
import sbt.testing.EventHandler
import sbt.testing.Logger
import sbt.testing.Selector
import sbt.testing.Status
import sbt.testing.SubclassFingerprint
import sbt.testing.SuiteSelector
import sbt.testing.Task
import sbt.testing.TaskDef

class ScalatestTest extends CiVisibilityInstrumentationTest {

  private static final long SESSION_END_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(20)

  def "test automation exclusions preserve a blocking failure and execute once"() {
    given:
    TestAutomationExcluded.executions().set(0)
    TestAutomationExcluded.skippedExecutions().set(0)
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
    TestAutomationExcluded.executions().get() == 1
    TestAutomationExcluded.skippedExecutions().get() == 0
    TEST_WRITER.toList().flatten().count { it.getTag("test.name") == "protected_failure" } == 1
    def testSpan = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "protected_failure" }
    testSpan != null
    testSpan.getTag("test.test_management.no_auto_retry") == true
    testSpan.getTag("test.test_management.prevent_failure_suppression") == true
    testSpan.getTag("test.test_management.is_test_disabled") == true
    testSpan.getTag("test.test_management.is_quarantined") == true
    testSpan.getTag("test.test_management.is_attempt_to_fix") == true
    testSpan.getTag("test.test_management.attempt_to_fix_passed") == null
    def skippedSpan = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "protected_skip" }
    skippedSpan != null
    skippedSpan.getTag("test.test_management.no_auto_retry") == true
    skippedSpan.getTag("test.test_management.prevent_failure_suppression") == true
    skippedSpan.getTag("test.status").toString() == "skip"
  }


  def "test automation no-auto-retry alone preserves quarantine suppression"() {
    given:
    TestAutomationNoRetry.executions().set(0)
    def id = new TestFQN("org.example.TestAutomationNoRetry", "no_retry_failure")
    givenQuarantinedTests([id])
    givenAttemptToFixTests([id])
    givenFlakyRetryEnabled(true)
    givenFlakyTests([id])
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestAutomationNoRetry], true)

    then:
    TestAutomationNoRetry.executions().get() == 1
    def testSpans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "no_retry_failure" }
    testSpans.size() == 1
    def testSpan = testSpans.first()
    testSpan.getTag("test.status").toString() == "fail"
    testSpan.getTag("test.test_management.no_auto_retry") == true
    testSpan.getTag("test.test_management.prevent_failure_suppression") == null
    testSpan.getTag("test.test_management.is_quarantined") == true
    testSpan.getTag("test.test_management.is_attempt_to_fix") == true
    testSpan.getTag("test.test_management.attempt_to_fix_passed") == null
  }

  def "test automation failure protection alone preserves automatic retries"() {
    given:
    TestAutomationPreventSuppression.executions().set(0)
    def id = new TestFQN("org.example.TestAutomationPreventSuppression", "blocking_failure")
    givenDisabledTests([id])
    givenQuarantinedTests([id])
    givenFlakyRetryEnabled(true)
    givenFlakyTests([id])

    when:
    runTests([TestAutomationPreventSuppression], false)

    then:
    TestAutomationPreventSuppression.executions().get() == 5
    def testSpans = TEST_WRITER.toList().flatten().findAll { it.getTag("test.name") == "blocking_failure" }
    testSpans.size() == 5 // Java's default ATR budget includes the initial execution.
    testSpans.count { it.getTag("test.is_retry") == true } == 4
    testSpans.count { it.getTag("test.final_status")?.toString() == "fail" } == 1
    testSpans.every { it.getTag("test.status").toString() == "fail" }
    testSpans.every { it.getTag("test.test_management.no_auto_retry") == null }
    testSpans.every { it.getTag("test.test_management.prevent_failure_suppression") == true }
    testSpans.every { it.getTag("test.test_management.is_test_disabled") == true }
    testSpans.every { it.getTag("test.test_management.is_quarantined") == true }
  }


  def "test automation no-auto-retry excludes #feature while the native control repeats"() {
    given:
    TestAutomationRetryEligibility.excludedExecutions().set(0)
    TestAutomationRetryEligibility.controlExecutions().set(0)
    def excludedId = new TestFQN("org.example.TestAutomationRetryEligibility", "excluded_pass")
    def controlId = new TestFQN("org.example.TestAutomationRetryEligibility", "control_pass")
    if (feature == "EFD") {
      givenEarlyFlakinessDetectionEnabled(true)
      givenKnownTests([new TestFQN("org.example.OtherSuite", "known")])
    } else {
      givenKnownTests([excludedId, controlId])
      givenAttemptToFixTests([excludedId, controlId])
    }

    when:
    runTests([TestAutomationRetryEligibility], true)

    then:
    TestAutomationRetryEligibility.excludedExecutions().get() == 1
    TestAutomationRetryEligibility.controlExecutions().get() == controlExecutions
    def testSpans = TEST_WRITER.toList().flatten()
    def excluded = testSpans.findAll { it.getTag("test.name") == "excluded_pass" }
    def control = testSpans.findAll { it.getTag("test.name") == "control_pass" }
    excluded.size() == 1
    control.size() == controlExecutions
    excluded.first().getTag("test.status").toString() == "pass"
    excluded.first().getTag("test.test_management.no_auto_retry") == true
    excluded.first().getTag("test.test_management.prevent_failure_suppression") == null
    excluded.first().getTag("test.is_retry") == null
    excluded.first().getTag("test.retry_reason") == null
    excluded.first().getTag("test.test_management.attempt_to_fix_passed") == null
    control.every { it.getTag("test.test_management.no_auto_retry") == null }
    control.count { it.getTag("test.is_retry") == true } == controlExecutions - 1
    if (feature == "EFD") {
      assert excluded.first().getTag("test.is_new") == true
    } else {
      assert excluded.first().getTag("test.test_management.is_attempt_to_fix") == true
    }

    where:
    feature         | controlExecutions
    "EFD"           | 3
    "Attempt to Fix" | 5
  }

  def "test #testcaseName"() {
    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                 | success | tests
    "test-succeed"               | true    | [TestSucceed]
    "test-succeed-flat-spec"     | true    | [TestSucceedFlatSpec]
    "test-succeed-parameterized" | true    | [TestSucceedParameterized]
    "test-failed"                | false   | [TestFailed]
    "test-ignored"               | true    | [TestIgnored]
    "test-canceled"              | true    | [TestIgnoredCanceled]
    "test-pending"               | true    | [TestIgnoredPending]
    "test-failed-suite"          | false   | [TestFailedSuite]
  }

  def "test ITR #testcaseName"() {
    givenSkippableTests(skippedTests)
    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                       | tests                    | skippedTests
    "test-itr-skipping"                | [TestSucceed]            | [new TestIdentifier("org.example.TestSucceed", "Example.add adds two numbers", null)]
    "test-itr-unskippable"             | [TestSucceedUnskippable] | [new TestIdentifier("org.example.TestSucceedUnskippable", "test should assert something", null)]
    "test-itr-unskippable-not-skipped" | [TestSucceedUnskippable] | []
  }

  def "test flaky retries #testcaseName"() {
    givenFlakyRetryEnabled(true)
    givenFlakyTests(retriedTests)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName               | success | tests                     | retriedTests
    "test-failed"              | false   | [TestFailed]              | []
    "test-retry-failed"        | false   | [TestFailed]              | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
    "test-retry-parameterized" | false   | [TestFailedParameterized] | [
      new TestFQN("org.example.TestFailedParameterized", "addition should correctly add two numbers")
    ]
    "test-failed-then-succeed" | true    | [TestFailedThenSucceed]   | [new TestFQN("org.example.TestFailedThenSucceed", "Example.add adds two numbers")]
  }

  def "test flaky retries with sbt framework #testcaseName"() {
    givenFlakyRetryEnabled(true)
    givenFlakyTests(retriedTests)

    runTestsWithSbtFramework(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                          | success | tests                           | retriedTests
    "test-sbt-async-ignored-then-succeed" | true    | [TestIgnoredAsync, TestSucceed] | []
    "test-failed-then-succeed"            | true    | [TestFailedThenSucceed]         | [new TestFQN("org.example.TestFailedThenSucceed", "Example.add adds two numbers")]
  }

  def "test reporting with sbt framework #testcaseName"() {
    runTestsWithSbtFramework(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName   | success | tests
    "test-succeed" | true    | [TestSucceed]
    "test-failed"  | false   | [TestFailed]
    "test-ignored" | true    | [TestIgnored]
  }

  def "test ITR skipping with sbt framework"() {
    givenSkippableTests([new TestIdentifier("org.example.TestSucceed", "Example.add adds two numbers", null)])
    runTestsWithSbtFramework([TestSucceed], true)

    assertSpansData("test-itr-skipping")
  }

  def "test early flakiness detection with sbt framework"() {
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    runTestsWithSbtFramework([TestSucceed], true)

    assertSpansData("test-efd-new-test")
  }

  def "test early flakiness detection mixed outcomes suppress failure and pass (#mode #testcaseName)"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    if (mode == "sbt") {
      runTestsWithSbtFramework([testClass], true)
    } else {
      runTests([testClass], true)
    }

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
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
    mode     | testcaseName | testClass                | firstStatus | secondStatus
    "runner" | "fail-pass"  | TestFailedThenSucceedEfd | fail        | pass
    "runner" | "pass-fail"  | TestSucceedThenFailEfd   | pass        | fail
    "sbt"    | "fail-pass"  | TestFailedThenSucceedEfd | fail        | pass
    "sbt"    | "pass-fail"  | TestSucceedThenFailEfd   | pass        | fail
  }

  def "test early flakiness detection fail then cancel preserves build failure (#mode)"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    if (mode == "sbt") {
      runTestsWithSbtFramework([TestFailedThenCancelEfd], false)
    } else {
      runTests([TestFailedThenCancelEfd], false)
    }

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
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

    where:
    mode << ["runner", "sbt"]
  }

  def "test early flakiness detection isolates policies across repeated suites with same test id"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestRepeatedSuitePassThenFailEfd], false)

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 6
    testSpans[0..2].every { it.getTag("test.status") == pass }
    testSpans[2].getTag("test.final_status") == pass
    testSpans[3..5].every { it.getTag("test.status") == fail }
    testSpans[3..4].every { it.getTag("test.failure_suppressed") == true }
    testSpans[5].getTag("test.failure_suppressed") == null
    testSpans[5].getTag("test.final_status") == fail
    testSpans[5].getTag("test.has_failed_all_retries") == true
    allSpans.findAll { it.getTag("span.kind") in ["test_module_end", "test_session_end"] }
    .every { it.getTag("test.status") == fail }
  }

  def "test early flakiness detection isolates policies across concurrent suites with same test id"() {
    given:
    TestConcurrentSuitePassThenFailEfd.reset()
    givenEarlyFlakinessDetectionEnabled(true)
    givenEarlyFlakinessDetectionExecutionsByDuration([new ExecutionsByDuration(Long.MAX_VALUE, 3)])
    givenKnownTests([])

    when:
    runTestsParallel([TestConcurrentSuitePassThenFailEfd], false)

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 6
    def passSpans = testSpans.findAll { it.getTag("test.status") == pass }
    def failSpans = testSpans.findAll { it.getTag("test.status") == fail }
    passSpans.size() == 3
    passSpans.count { it.getTag("test.final_status") == pass } == 1
    failSpans.size() == 3
    failSpans.count { it.getTag("test.failure_suppressed") == true } == 2
    failSpans.count { it.getTag("test.failure_suppressed") == null && it.getTag("test.final_status") == fail && it.getTag("test.has_failed_all_retries") == true } == 1
    allSpans.findAll { it.getTag("span.kind") in ["test_module_end", "test_session_end"] }
    .every { it.getTag("test.status") == fail }
  }

  def "test early flakiness detection all-failing test fails build and sets has_failed_all_retries"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTestsWithSbtFramework([TestFailed], false)

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 3
    testSpans[0].getTag("test.failure_suppressed") == true
    testSpans[1].getTag("test.failure_suppressed") == true
    testSpans[2].getTag("test.failure_suppressed") == null
    testSpans[2].getTag("test.final_status") == fail
    testSpans[2].getTag("test.has_failed_all_retries") == true
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status") == fail }
  }

  def "test early flakiness detection very slow failing test runs once and fails build"() {
    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTestsWithSbtFramework([TestFailedVerySlow], false)

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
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

  def "test management with sbt framework #testcaseName"() {
    givenQuarantinedTests(quarantined)
    givenDisabledTests(disabled)

    runTestsWithSbtFramework([TestFailed], true)

    assertSpansData(testcaseName)

    where:
    testcaseName              | quarantined                                                            | disabled
    "test-quarantined-failed" | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")] | []
    "test-disabled-failed"    | []                                                                     | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
  }

  def "test parallel test execution reporting via TestSortingReporter"() {
    when:
    runTestsParallel([TestParallelSucceed], true)

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 2
    testSpans.collect { it.getTag("test.name") }.toSet() == ["Example.add adds two numbers", "Example.multiply multiplies two numbers"].toSet()
    testSpans.every { it.getTag("test.status").toString() == "pass" }
    def suiteSpans = allSpans.findAll { it.getTag("span.kind") == "test_suite_end" }
    suiteSpans.size() == 1
    suiteSpans.first().getTag("test.suite") == "org.example.TestParallelSucceed"
  }

  def "test flaky retries with ParallelTestExecution via TestSortingReporter"() {
    given:
    TestParallelFailedThenSucceed.executions().set(0)
    givenFlakyRetryEnabled(true)
    givenFlakyTests([new TestFQN("org.example.TestParallelFailedThenSucceed", "Example.add adds two numbers")])

    when:
    runTestsParallel([TestParallelFailedThenSucceed], true)

    then:
    spanFilter.waitForSpan({ it.spanType == "test_session_end" }, SESSION_END_TIMEOUT_MILLIS)
    TestParallelFailedThenSucceed.executions().get() == 2
    def testSpans = TEST_WRITER.toList().flatten().findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 2
    testSpans.count { it.getTag("test.status").toString() == "fail" } == 1
    testSpans.count { it.getTag("test.status").toString() == "pass" && it.getTag("test.is_retry") == true } == 1
  }

  def "test early flakiness detection #testcaseName"() {
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(knownTestsList)

    runTests(tests)

    assertSpansData(testcaseName)

    where:
    testcaseName                        | tests                  | knownTestsList
    "test-efd-known-test"               | [TestSucceed]          | [new TestFQN("org.example.TestSucceed", "Example.add adds two numbers")]
    "test-efd-new-test"                 | [TestSucceed]          | []
    "test-efd-new-slow-test"            | [TestSucceedSlow]      | [] // is executed only twice
    "test-efd-faulty-session-threshold" | [TestSucceedMoreCases] | []
    "test-efd-skip-new-test"            | [TestSucceedSkipEfd]   | []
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
    testcaseName              | tests        | quarantined
    "test-quarantined-failed" | [TestFailed] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
  }

  def "test quarantined auto-retries #testcaseName"() {
    givenQuarantinedTests(quarantined)

    givenFlakyRetryEnabled(true)
    givenFlakyTests(retried)

    // every test retry fails, but the build status is successful
    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                  | tests        | quarantined                                                             | retried
    "test-quarantined-failed-atr" | [TestFailed] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
  }

  def "test quarantined early flakiness detection #testcaseName"() {
    givenQuarantinedTests(quarantined)

    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(known)

    // every retry fails, but the build status is successful
    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                    | tests        | quarantined                                                             | known
    "test-quarantined-failed-known" | [TestFailed] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
    "test-quarantined-failed-efd"   | [TestFailed] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")] | []
  }

  def "test disabled #testcaseName"() {
    givenDisabledTests(disabled)

    runTests(tests, true)

    assertSpansData(testcaseName)

    where:
    testcaseName           | tests        | disabled
    "test-disabled-failed" | [TestFailed] | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
  }

  def "test attempt to fix #testcaseName"() {
    givenQuarantinedTests(quarantined)
    givenDisabledTests(disabled)
    givenAttemptToFixTests(attemptToFix)

    runTests(tests, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                                | success | tests         | attemptToFix                                                             | quarantined                                                              | disabled
    "test-attempt-to-fix-failed"                | false   | [TestFailed]  | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]  | []                                                                       | []
    "test-attempt-to-fix-succeeded"             | true    | [TestSucceed] | [new TestFQN("org.example.TestSucceed", "Example.add adds two numbers")] | []                                                                       | []
    "test-attempt-to-fix-quarantined-failed"    | false   | [TestFailed]  | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]  | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]  | []
    "test-attempt-to-fix-quarantined-succeeded" | true    | [TestSucceed] | [new TestFQN("org.example.TestSucceed", "Example.add adds two numbers")] | [new TestFQN("org.example.TestSucceed", "Example.add adds two numbers")] | []
    "test-attempt-to-fix-disabled-failed"       | false   | [TestFailed]  | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]  | []                                                                       | [new TestFQN("org.example.TestFailed", "Example.add adds two numbers")]
    "test-attempt-to-fix-disabled-succeeded"    | true    | [TestSucceed] | [new TestFQN("org.example.TestSucceed", "Example.add adds two numbers")] | []                                                                       | [new TestFQN("org.example.TestSucceed", "Example.add adds two numbers")]
  }

  def "test capabilities tagging #testcaseName"() {
    setup:
    runTests([TestSucceed], true)

    expect:
    assertCapabilities(ScalatestUtils.CAPABILITIES, 4)
  }

  @Override
  String instrumentedLibraryName() {
    return "scalatest"
  }

  @Override
  String instrumentedLibraryVersion() {
    return ScalatestUtils.scalatestVersion
  }

  void runTests(List<Class<?>> tests, boolean expectSuccess = true, List<String> extraArgs = []) {
    def runnerArguments = ["-o"] + extraArgs // standard out reporting
    for (Class<?> test : tests) {
      runnerArguments += ["-s", test.name]
    }

    def result = Runner.run((String[]) runnerArguments.toArray(new String[0]))
    if (result != expectSuccess) {
      throw new AssertionError("Expected $expectSuccess execution status, got $result")
    }
  }

  void runTestsParallel(List<Class<?>> tests, boolean expectSuccess = true) {
    // parallel execution activates TestSortingReporter
    runTests(tests, expectSuccess, ["-P"])
  }

  void runTestsWithSbtFramework(List<Class<?>> tests, boolean expectSuccess = true) {
    def framework = new Framework()
    def fingerprint = framework.fingerprints().find { it instanceof SubclassFingerprint }
    def taskDefs = tests.collect {
      new TaskDef(it.name, fingerprint, false, [new SuiteSelector()] as Selector[])
    } as TaskDef[]

    def runner = framework.runner([] as String[], [] as String[], getClass().classLoader)
    def events = []
    EventHandler eventHandler = { Event event -> events << event }
    Deque<Task> tasks = new ArrayDeque<>(Arrays.asList(runner.tasks(taskDefs)))
    while (!tasks.isEmpty()) {
      tasks.addAll(tasks.poll().execute(eventHandler, [] as Logger[]))
    }
    runner.done()

    def result = events.every { it.status() != Status.Failure && it.status() != Status.Error }
    if (result != expectSuccess) {
      throw new AssertionError("Expected $expectSuccess execution status, got $result")
    }
  }
}
