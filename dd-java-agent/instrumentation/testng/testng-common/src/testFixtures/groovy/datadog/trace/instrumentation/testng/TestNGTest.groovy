package datadog.trace.instrumentation.testng

import datadog.trace.api.civisibility.config.TestFQN
import datadog.trace.api.civisibility.config.TestIdentifier
import datadog.trace.civisibility.CiVisibilityInstrumentationTest
import datadog.trace.civisibility.diff.LineDiff
import org.example.*
import org.junit.jupiter.api.Assumptions
import org.testng.TestNG
import org.testng.IAnnotationTransformer
import org.testng.xml.SuiteXmlParser
import org.testng.xml.XmlSuite

abstract class TestNGTest extends CiVisibilityInstrumentationTest {

  static testOutputDir = "build/tmp/test-output"

  static currentTestNGVersion = TestNGUtils.getTestNGVersion()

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
    runTests([TestAutomationExcluded], null, false)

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

  def "test automation exclusions use effective inherited groups"() {
    given:
    TestInheritedGroupsExcluded.executions = 0
    def id = new TestFQN(TestInheritedGroupsExcluded.name, "inherited_groups")
    givenDisabledTests([id])

    when:
    runTests([TestInheritedGroupsExcluded])

    then:
    TestInheritedGroupsExcluded.executions == 1
    def testSpan = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "inherited_groups" }
    testSpan.getTag("test.status").toString() == "pass"
    testSpan.getTag("test.test_management.prevent_failure_suppression") == true
    testSpan.getTag("test.test_management.is_test_disabled") == true
  }

  def "test automation exclusions use effective transformed groups"() {
    given:
    TestTransformedGroupsExcluded.executions = 0
    def id = new TestFQN(TestTransformedGroupsExcluded.name, "transformed_groups")
    givenDisabledTests([id])
    def transformer = [transform: { annotation, testClass, constructor, method ->
        if (method?.name == "transformed_groups") {
          annotation.setGroups(["datadog_prevent_failure_suppression"] as String[])
        }
      }] as IAnnotationTransformer

    when:
    runTests([TestTransformedGroupsExcluded], null, true, { TestNG testNG -> testNG.addListener(transformer) })

    then:
    TestTransformedGroupsExcluded.executions == 1
    def testSpan = TEST_WRITER.toList().flatten().find { it.getTag("test.name") == "transformed_groups" }
    testSpan.getTag("test.status").toString() == "pass"
    testSpan.getTag("test.test_management.prevent_failure_suppression") == true
    testSpan.getTag("test.test_management.is_test_disabled") == true
  }

  def "test #testcaseName"() {
    runTests(tests, null, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                             | success | tests
    "test-succeed"                           | true    | [TestSucceed]
    "test-inheritance"                       | true    | [TestInheritance]
    "test-failed"                            | false   | [TestFailed]
    "test-failed-with-success-percentage"    | true    | [TestFailedWithSuccessPercentage]
    "test-error"                             | false   | [TestError]
    "test-skipped"                           | true    | [TestSkipped]
    "test-parameterized"                     | true    | [TestParameterized]
    "test-parameterized-modifies-params"     | true    | [TestParameterizedModifiesParams]
    "test-success-with-groups"               | true    | [TestSucceedGroups]
    "test-success-and-skipped"               | true    | [TestSucceedAndSkipped]
    "test-success-and-failure"               | false   | [TestFailedAndSucceed]
    "test-suite-teardown-failure"            | false   | [TestFailedSuiteTearDown]
    "test-multiple-successful-suites"        | true    | [TestSucceed, TestSucceedAndSkipped]
    "test-successful-suite-and-failed-suite" | false   | [TestSucceed, TestFailedAndSucceed]
    "test-nested-successful-suites"          | true    | [TestSucceedNested, TestSucceedNested.NestedSuite]
    "test-factory-data-provider"             | true    | [TestSucceedDataProvider]
  }

  def "test skips without start notification #testcaseName"() {
    runTests(tests, null, success)

    assertSpansData(testcaseName, [:], ignoreSkipReason ? ["content.meta.['test.skip_reason']"] : [])
    def skippedTests = TEST_WRITER.flatten().findAll { it.spanType?.toString() == "test" && it.getTag("test.status")?.toString() == "skip" }
    assert !skippedTests.isEmpty()
    assert skippedTests.every { it.getTag("test.skip_reason")?.toString()?.trim() }

    where:
    // the skip reasons for these tests vary across TestNG versions
    testcaseName                 | success | tests                   | ignoreSkipReason
    "test-class-skipped"         | true    | [TestSkippedClass]      | TestNGUtils.isTestStartMissingOnSkip(currentTestNGVersion)
    "test-suite-setup-failure"   | false   | [TestFailedSuiteSetup]  | TestNGUtils.isTestStartMissingOnSkip(currentTestNGVersion)
    "test-nested-skipped-suites" | true    | [TestSkippedNested]     | TestNGUtils.isTestStartMissingOnSkip(currentTestNGVersion)
    "test-skipped-dependency"    | false   | [TestSkippedDependency] | true
  }

  def "test parallel execution #testcaseName"() {
    runTests(tests, parallelMode)

    assertSpansData(testcaseName)

    where:
    testcaseName                                | tests                 | parallelMode
    "test-successful-test-cases-in-parallel"    | [TestSucceedMultiple] | "methods"
    "test-parameterized-test-cases-in-parallel" | [TestParameterized]   | "methods"
  }

  def "test XML suites #testcaseName"() {
    def xmlSuite = null
    TestNGTest.classLoader.getResourceAsStream(testcaseName + "/suite.xml").withCloseable {
      xmlSuite = new SuiteXmlParser().parse("testng.xml", it, true)
    }
    runXmlSuites([xmlSuite], parallelMode)

    assertSpansData(testcaseName)

    where:
    testcaseName                                                                      | parallelMode
    "test-successful-test-cases-in-TESTS-parallel-mode"                               | "tests"
    "test-successful-test-cases-in-TESTS-parallel-mode-not-all-test-methods-included" | "tests"
    "test-successful-test-cases-in-TESTS-parallel-mode-same-test-case"                | "tests"
  }

  def "test ITR #testcaseName"() {
    givenSkippableTests(skippedTests)
    runTests(tests, null)

    assertSpansData(testcaseName)

    where:
    testcaseName                              | tests                     | skippedTests
    "test-itr-skipping"                       | [TestFailedAndSucceed]    | [
      new TestIdentifier("org.example.TestFailedAndSucceed", "test_another_succeed", null),
      new TestIdentifier("org.example.TestFailedAndSucceed", "test_failed", null)
    ]
    "test-itr-skipping-parameterized"         | [TestParameterized]       | [
      new TestIdentifier("org.example.TestParameterized", "parameterized_test_succeed", '{"arguments":{"0":"hello","1":"true"}}')
    ]
    "test-itr-skipping-factory-data-provider" | [TestSucceedDataProvider] | [new TestIdentifier("org.example.TestSucceedDataProvider", "testMethod", null)]
    "test-itr-unskippable"                    | [TestSucceedUnskippable]  | [new TestIdentifier("org.example.TestSucceedUnskippable", "test_succeed", null)]
    "test-itr-unskippable-not-skipped"        | [TestSucceedUnskippable]  | []
  }

  def "test flaky retries #testcaseName"() {
    Assumptions.assumeTrue(TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))

    givenFlakyRetryEnabled(true)
    givenFlakyTests(retriedTests)
    runTests(tests, null, success)

    assertSpansData(testcaseName)

    where:
    testcaseName               | success | tests                     | retriedTests
    "test-failed"              | false   | [TestFailed]              | []
    "test-skipped"             | true    | [TestSkipped]             | [new TestFQN("org.example.TestSkipped", "test_skipped")]
    "test-retry-failed"        | false   | [TestFailed]              | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-retry-error"         | false   | [TestError]               | [new TestFQN("org.example.TestError", "test_error")]
    "test-retry-parameterized" | false   | [TestFailedParameterized] | [new TestFQN("org.example.TestFailedParameterized", "parameterized_test_succeed")]
    "test-failed-then-succeed" | true    | [TestFailedThenSucceed]   | [new TestFQN("org.example.TestFailedThenSucceed", "test_failed")]
  }

  def "test early flakiness detection #testcaseName"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(knownTestsList)

    runTests(tests, null, success)

    assertSpansData(testcaseName)

    where:
    testcaseName                        | success | tests                  | knownTestsList
    "test-efd-known-test"               | true    | [TestSucceed]          | [new TestFQN("org.example.TestSucceed", "test_succeed")]
    "test-efd-known-parameterized-test" | true    | [TestParameterized]    | [new TestFQN("org.example.TestParameterized", "parameterized_test_succeed")]
    "test-efd-new-test"                 | true    | [TestSucceed]          | []
    "test-efd-new-parameterized-test"   | true    | [TestParameterized]    | []
    "test-efd-known-tests-and-new-test" | false   | [TestFailedAndSucceed] | [
      new TestFQN("org.example.TestFailedAndSucceed", "test_failed"),
      new TestFQN("org.example.TestFailedAndSucceed", "test_succeed")
    ]
    "test-efd-new-slow-test"            | true    | [TestSucceedSlow]      | [] // is executed only twice
    "test-efd-new-very-slow-test"       | true    | [TestSucceedVerySlow]  | [] // is executed only once
    "test-efd-faulty-session-threshold" | false   | [TestFailedAndSucceed] | []
    "test-efd-skip-new-test"            | true    | [TestSucceedSkipEfd]   | []
    "test-efd-new-flaky-test-pass-fail" | true    | [TestSucceedAndThenFail] | []
    "test-efd-new-flaky-test-fail-pass" | true    | [TestFailAndThenSucceed] | []
  }

  def "test early flakiness detection very slow failing test runs once and fails build"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFailedVerySlow], null, false)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    testSpans.size() == 1
    testSpans[0].getTag("test.status").toString() == "fail"
    testSpans[0].getTag("test.failure_suppressed") == null
    testSpans[0].getTag("test.final_status").toString() == "fail"
    testSpans[0].getTag("test.has_failed_all_retries") == null
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status").toString() == "fail" }
  }

  def "test early flakiness detection fail then skip preserves build failure"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFailAndThenSkip], null, false)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    testSpans.size() == 2
    testSpans[0].getTag("test.status").toString() == "fail"
    testSpans[0].getTag("test.failure_suppressed") == true
    testSpans[0].getTag("test.final_status") == null
    testSpans[1].getTag("test.status").toString() == "skip"
    testSpans[1].getTag("test.is_retry") == true
    testSpans[1].getTag("test.retry_reason").toString() == "early_flake_detection"
    testSpans[1].getTag("test.failure_suppressed") == null
    testSpans[1].getTag("test.final_status").toString() == "fail"
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status").toString() == "fail" }
  }

  def "test early flakiness detection invocationCount isolates policy per invocation"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestInvocationCountPassThenFail], null, false)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }.sort { it.startTime }
    def passSpans = testSpans.findAll { it.getTag("test.status").toString() == "pass" }
    def failSpans = testSpans.findAll { it.getTag("test.status").toString() == "fail" }
    passSpans.size() == 3
    passSpans[2].getTag("test.final_status").toString() == "pass"
    failSpans.size() >= 1
    failSpans.every {
      it.getTag("test.is_retry") == null &&
        it.getTag("test.failure_suppressed") == null &&
        it.getTag("test.final_status").toString() == "fail" &&
        it.getTag("test.has_failed_all_retries") == null
    }
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status").toString() == "fail" }
  }

  def "test early flakiness detection invocationCount counts test identity once toward threshold"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([new TestFQN("org.example.KnownSuite", "known_test")])

    when:
    runTests([TestInvocationCountThreshold], null, true)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def repeatedSpans = allSpans.findAll { it.getTag("span.kind") == "test" && it.getTag("test.name") == "test_repeated" }
    def followingSpans = allSpans.findAll { it.getTag("span.kind") == "test" && it.getTag("test.name") == "test_following_new" }
    repeatedSpans.size() == 5
    followingSpans.size() == 3
  }

  def "test early flakiness detection parallel data provider retries distinct rows"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    TestParallelDataProviderEfd.reset()
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestParallelDataProviderEfd], null, true, { TestNG testNG ->
      testNG.setDataProviderThreadCount(1)
    })

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" }
    def firstRowSpans = testSpans.findAll { it.getTag("test.parameters")?.toString()?.contains("first") }.sort { it.startTime }
    def secondRowSpans = testSpans.findAll { it.getTag("test.parameters")?.toString()?.contains("second") }.sort { it.startTime }
    [firstRowSpans, secondRowSpans].every { rowSpans ->
      rowSpans.size() == 2 &&
        rowSpans[0].getTag("test.status").toString() == "fail" &&
        rowSpans[0].getTag("test.failure_suppressed") == true &&
        rowSpans[1].getTag("test.status").toString() == "pass" &&
        rowSpans[1].getTag("test.is_retry") == true &&
        rowSpans[1].getTag("test.final_status").toString() == "pass"
    }
  }

  def "test early flakiness detection pooled invocationCount counts test identity once toward threshold"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([new TestFQN("org.example.KnownSuite", "known_test")])

    when:
    runTests([TestPooledInvocationCountThreshold], null, true)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def repeatedSpans = allSpans.findAll { it.getTag("span.kind") == "test" && it.getTag("test.name") == "test_repeated_pooled" }
    def followingSpans = allSpans.findAll { it.getTag("span.kind") == "test" && it.getTag("test.name") == "test_following_new" }
    repeatedSpans.size() == 6
    followingSpans.size() == 3
  }

  def "test auto test retries pooled invocationCount retries independent invocations"() {
    Assumptions.assumeTrue(TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))

    given:
    givenFlakyRetryEnabled(true)
    givenFlakyTests([new TestFQN("org.example.TestPooledInvocationCountAtr", "test_pooled_atr")])

    when:
    runTests([TestPooledInvocationCountAtr], null, true)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" && it.getTag("test.name") == "test_pooled_atr" }
    def failSpans = testSpans.findAll { it.getTag("test.status").toString() == "fail" }
    def passSpans = testSpans.findAll { it.getTag("test.status").toString() == "pass" }
    testSpans.size() == 4
    failSpans.size() == 2
    failSpans.every { it.getTag("test.failure_suppressed") == true }
    passSpans.size() == 2
    passSpans.every {
      it.getTag("test.is_retry") == true &&
        it.getTag("test.retry_reason").toString() == "auto_test_retry" &&
        it.getTag("test.final_status").toString() == "pass"
    }
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status").toString() == "pass" }
  }

  def "test early flakiness detection factory instances retry independently"() {
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    given:
    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests([])

    when:
    runTests([TestFactoryEfd], null, true)

    then:
    def allSpans = TEST_WRITER.toList().flatten()
    def testSpans = allSpans.findAll { it.getTag("span.kind") == "test" && it.getTag("test.name") == "test_factory_efd" }
    def failSpans = testSpans.findAll { it.getTag("test.status").toString() == "fail" }
    def passSpans = testSpans.findAll { it.getTag("test.status").toString() == "pass" }
    testSpans.size() == 4
    failSpans.size() == 2
    failSpans.every { it.getTag("test.failure_suppressed") == true }
    passSpans.size() == 2
    passSpans.every {
      it.getTag("test.is_retry") == true &&
        it.getTag("test.final_status").toString() == "pass"
    }
    allSpans.findAll { it.getTag("span.kind") in ["test_suite_end", "test_module_end", "test_session_end"] }
    .every { it.getTag("test.status").toString() == "pass" }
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
    Assumptions.assumeTrue(TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))

    givenQuarantinedTests(quarantined)

    runTests(tests, null, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                            | tests                     | quarantined
    "test-quarantined-failed"               | [TestFailed]              | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-quarantined-failed-parameterized" | [TestFailedParameterized] | [new TestFQN("org.example.TestFailedParameterized", "parameterized_test_succeed")]
  }

  def "test quarantined auto-retries #testcaseName"() {
    Assumptions.assumeTrue(TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))

    givenQuarantinedTests(quarantined)

    givenFlakyRetryEnabled(true)
    givenFlakyTests(retried)

    // every test retry fails, but the build status is successful
    runTests(tests, null, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                  | tests        | quarantined                                            | retried
    "test-quarantined-failed-atr" | [TestFailed] | [new TestFQN("org.example.TestFailed", "test_failed")] | [new TestFQN("org.example.TestFailed", "test_failed")]
  }

  def "test quarantined early flakiness detection #testcaseName"() {
    Assumptions.assumeTrue(TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))

    givenQuarantinedTests(quarantined)

    givenEarlyFlakinessDetectionEnabled(true)
    givenKnownTests(known)

    // every retry fails, but the build status is successful
    runTests(tests, null, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                    | tests        | quarantined                                            | known
    "test-quarantined-failed-known" | [TestFailed] | [new TestFQN("org.example.TestFailed", "test_failed")] | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-quarantined-failed-efd"   | [TestFailed] | [new TestFQN("org.example.TestFailed", "test_failed")] | []
  }

  def "test disabled #testcaseName"() {
    givenDisabledTests(disabled)

    runTests(tests, null, true)

    assertSpansData(testcaseName)

    where:
    testcaseName                         | tests                     | disabled
    "test-disabled-failed"               | [TestFailed]              | [new TestFQN("org.example.TestFailed", "test_failed")]
    "test-disabled-failed-parameterized" | [TestFailedParameterized] | [new TestFQN("org.example.TestFailedParameterized", "parameterized_test_succeed")]
  }

  def "test attempt to fix #testcaseName"() {
    Assumptions.assumeTrue(TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))
    Assumptions.assumeTrue(TestNGUtils.isEFDSupported(currentTestNGVersion))

    givenQuarantinedTests(quarantined)
    givenDisabledTests(disabled)
    givenAttemptToFixTests(attemptToFix)

    runTests(tests, null, success)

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

  def "test known tests ordering #testcaseName"() {
    Assumptions.assumeTrue(TestNGUtils.isTestOrderingSupported(currentTestNGVersion))

    givenKnownTests(knownTestsList)

    runTests(tests)

    assertTestsOrder(expectedOrder)

    where:
    testcaseName       | tests                                      | knownTestsList                                              | expectedOrder
    "ordering-methods" | [TestSucceedAndSkipped]                    | [test("org.example.TestSucceedAndSkipped", "test_skipped")] | [
      test("org.example.TestSucceedAndSkipped", "test_succeed"),
      test("org.example.TestSucceedAndSkipped", "test_skipped")
    ]
    "ordering-classes" | [TestSucceedNested, TestSucceedAndSkipped] | [
      test('org.example.TestSucceedAndSkipped', 'test_succeed'),
      test('org.example.TestSucceedAndSkipped', 'test_skipped'),
      test('org.example.TestSucceedNested$NestedSuite', 'test_succeed_nested'),
    ]                                                                                                                             | [
      test('org.example.TestSucceedNested', 'test_succeed'),
      test('org.example.TestSucceedAndSkipped', 'test_skipped'),
      test('org.example.TestSucceedAndSkipped', 'test_succeed'),
      test('org.example.TestSucceedNested$NestedSuite', 'test_succeed_nested'),
    ]
  }

  def "test capabilities tagging #testcaseName"() {
    Assumptions.assumeTrue(assumption)

    runTests([TestSucceed], null, true)

    assertCapabilities(capabilities, 4)

    where:
    testcaseName                                 | capabilities                    | assumption
    "test-capabilities-base"                     | TestNGUtils.capabilities("6.0") | (!TestNGUtils.isTestOrderingSupported(currentTestNGVersion) && !TestNGUtils.isEFDSupported(currentTestNGVersion) && !TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))
    "test-capabilities-ordering"                 | TestNGUtils.capabilities("7.0") | (TestNGUtils.isTestOrderingSupported(currentTestNGVersion) && !TestNGUtils.isEFDSupported(currentTestNGVersion) && !TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))
    "test-capabilities-ordering-efd-suppression" | TestNGUtils.capabilities("7.5") | (TestNGUtils.isTestOrderingSupported(currentTestNGVersion) && TestNGUtils.isEFDSupported(currentTestNGVersion) && TestNGUtils.isExceptionSuppressionSupported(currentTestNGVersion))
  }

  protected void runTests(List<Class> testClasses, String parallelMode = null, boolean expectSuccess = true, Closure configure = null) {
    TestEventsHandlerHolder.start()

    def testNG = new TestNG()
    testNG.setOutputDirectory(testOutputDir)
    Class[] testClassesArray = testClasses.toArray(new Class[0])
    testNG.setTestClasses(testClassesArray)
    configure?.call(testNG)
    if (parallelMode != null) {
      testNG.setParallel(parallelMode)
    }

    Throwable runError = null
    try {
      testNG.run()
    } catch (Throwable t) {
      runError = t
    }
    if (expectSuccess && runError != null) {
      throw new AssertionError("Expected successful execution, got error", runError)
    }
    if (expectSuccess && testNG.hasFailure()) {
      throw new AssertionError("Expected successful execution, but reported status is failed")
    }
    if (!expectSuccess && runError == null && !testNG.hasFailure()) {
      throw new AssertionError("Expected failed execution, but reported status is successful")
    }

    TestEventsHandlerHolder.stop()
  }

  private void runXmlSuites(List<XmlSuite> suites, String parallelMode = null) {
    TestEventsHandlerHolder.start()

    def testNG = new TestNG()
    testNG.setOutputDirectory(testOutputDir)
    testNG.setXmlSuites(suites)
    if (parallelMode != null) {
      testNG.setParallel(parallelMode)
    }

    try {
      testNG.run()
    } catch (Throwable ignored) {
      // Ignored
    }

    TestEventsHandlerHolder.stop()
  }

  @Override
  String instrumentedLibraryName() {
    TracingListener.FRAMEWORK_NAME
  }

  @Override
  String instrumentedLibraryVersion() {
    TracingListener.FRAMEWORK_VERSION
  }
}
