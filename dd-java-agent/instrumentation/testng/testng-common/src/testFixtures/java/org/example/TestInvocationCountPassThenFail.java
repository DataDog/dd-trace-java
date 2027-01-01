package org.example;

import static org.testng.Assert.fail;

import org.testng.annotations.Test;

public class TestInvocationCountPassThenFail {

  private int executions;

  @Test(invocationCount = 2)
  public void test_invocation_count_pass_then_fail() {
    if (++executions > 3) {
      fail("second invocation failed");
    }
  }
}
