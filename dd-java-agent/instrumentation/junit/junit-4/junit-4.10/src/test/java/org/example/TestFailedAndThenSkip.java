package org.example;

import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import org.junit.Test;

public class TestFailedAndThenSkip {

  public static int EXECUTIONS = 0;

  @Test
  public void test_fail_and_then_skip() {
    if (++EXECUTIONS == 1) {
      fail("first attempt failed");
    }
    assumeTrue("second attempt skipped", false);
  }
}
