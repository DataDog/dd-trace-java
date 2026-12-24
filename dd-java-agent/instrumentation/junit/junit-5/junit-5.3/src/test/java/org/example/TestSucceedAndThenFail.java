package org.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class TestSucceedAndThenFail {

  public static int EXECUTIONS = 0;

  @Test
  public void test_succeed_and_then_fail() {
    assertTrue(++EXECUTIONS < 2);
  }
}
