package org.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.karatelabs.core.Runner;
import io.karatelabs.core.SuiteResult;
import org.junit.jupiter.api.Test;

public class TestFailTagRetryDoesNotAbortSuiteKarate {

  private static int attempts;

  public static void resetAttempts() {
    attempts = 0;
  }

  public static void failFirstAttempt() {
    assertTrue(++attempts > 1);
  }

  @Test
  public void test() {
    attempts = 0;
    SuiteResult result =
        Runner.path("classpath:org/example/test_efd_fail_tag_retry_does_not_abort_suite.feature")
            .parallel(1);
    assertEquals(0, result.getScenarioFailedCount(), () -> result.getErrors().toString());
  }
}
