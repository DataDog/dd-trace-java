package org.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class TestFailedAndThenSucceed {

  public static int EXECUTIONS = 0;

  @Test
  public void test_fail_and_then_succeed() {
    assertTrue(++EXECUTIONS >= 2);
  }
}
