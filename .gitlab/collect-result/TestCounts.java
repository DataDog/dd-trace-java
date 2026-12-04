record TestCounts(long tests, long failures, long errors, long skipped) {
  static final TestCounts ZERO = new TestCounts(0, 0, 0, 0);

  TestCounts plus(TestCounts other) {
    return new TestCounts(
        tests + other.tests,
        failures + other.failures,
        errors + other.errors,
        skipped + other.skipped);
  }

  static final class Accumulator {
    private long tests;
    private long failures;
    private long errors;
    private long skipped;

    void countElement(String localName) {
      switch (localName) {
        case "testcase" -> tests++;
        case "failure" -> failures++;
        case "error" -> errors++;
        case "skipped" -> skipped++;
        default -> {}
      }
    }

    TestCounts totals() {
      return new TestCounts(tests, failures, errors, skipped);
    }
  }
}
