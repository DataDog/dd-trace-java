package org.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.karatelabs.core.Runner;
import io.karatelabs.core.SuiteResult;
import org.junit.jupiter.api.Test;

public class TestFailTagRetryDoesNotAbortSuiteKarate {

  @Test
  public void test() {
    SuiteResult result =
        Runner.path("classpath:org/example/test_efd_fail_tag_retry_does_not_abort_suite.feature")
            .parallel(1);
    assertEquals(0, result.getScenarioFailedCount(), () -> result.getErrors().toString());
  }
}
