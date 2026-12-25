package org.example;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TestFailedAndThenSucceed {

  public static int EXECUTIONS = 0;

  @Test
  public void test_fail_and_then_succeed() {
    assertTrue(++EXECUTIONS >= 2);
  }
}
