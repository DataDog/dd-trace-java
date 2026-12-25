package org.example;

import org.testng.annotations.Test;

public class TestPooledInvocationCountThreshold {

  @Test(invocationCount = 4, threadPoolSize = 2)
  public void test_repeated_pooled() {}

  @Test(dependsOnMethods = "test_repeated_pooled")
  public void test_following_new() {}
}
