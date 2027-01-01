package org.example;

import org.testng.annotations.Test;

public class TestInvocationCountThreshold {

  @Test(invocationCount = 3)
  public void test_repeated() {}

  @Test(dependsOnMethods = "test_repeated")
  public void test_following_new() {}
}
