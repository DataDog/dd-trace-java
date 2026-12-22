import datadog.trace.instrumentation.testng.TestNGTest

class TestNG7Test extends TestNGTest {

  private static final String ASSERTION_ERROR_TYPE = detectAssertionErrorType()

  // Fixtures whose failure comes from org.testng.Assert, which throws
  // java.lang.AssertionError on TestNG < 7.13 and org.opentest4j.AssertionFailedError on 7.13+.
  private static final Set<String> ASSERTION_ERROR_TYPE_FIXTURES = [
    "test-attempt-to-fix-disabled-failed",
    "test-attempt-to-fix-failed",
    "test-attempt-to-fix-quarantined-failed",
    "test-efd-faulty-session-threshold",
    "test-efd-known-tests-and-new-test",
    "test-efd-new-flaky-test-fail-pass",
    "test-efd-new-flaky-test-pass-fail",
    "test-failed",
    "test-failed-then-succeed",
    "test-failed-with-success-percentage",
    "test-quarantined-failed",
    "test-quarantined-failed-atr",
    "test-quarantined-failed-efd",
    "test-quarantined-failed-known",
    "test-retry-failed",
    "test-skipped-dependency",
    "test-success-and-failure",
    "test-successful-suite-and-failed-suite",
  ] as Set

  private static String detectAssertionErrorType() {
    try {
      org.testng.Assert.assertTrue(false)
    } catch (Throwable t) {
      return t.class.name
    }
    throw new IllegalStateException("org.testng.Assert.assertTrue(false) did not throw")
  }

  @Override
  def assertSpansData(String testcaseName, Map<String, String> replacements, List<String> ignoredTags) {
    def effectiveReplacements = ASSERTION_ERROR_TYPE_FIXTURES.contains(testcaseName)
      ? ["content.meta.['error.type']": ASSERTION_ERROR_TYPE] + replacements
      : replacements
    return super.assertSpansData(testcaseName, effectiveReplacements, ignoredTags)
  }
}
