package org.example;

import static org.testng.Assert.fail;

import org.testng.SkipException;
import org.testng.annotations.Test;

public class TestFailAndThenSkip {

  private int executions;

  @Test
  public void test_fail_and_then_skip() {
    if (++executions == 1) {
      fail("first attempt failed");
    }
    throw new SkipException("second attempt skipped");
  }
}
