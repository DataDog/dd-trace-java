package org.example;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

public class TestFailedAndThenSkip {

  public static int EXECUTIONS = 0;

  @Test
  public void test_fail_and_then_skip() {
    if (++EXECUTIONS == 1) {
      fail("first attempt failed");
    }
    assumeTrue(false, "second attempt skipped");
  }
}
