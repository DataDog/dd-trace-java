package org.example;

import org.testng.annotations.Test;

public class TestPooledInvocationCountAtr {

  private final ThreadLocal<Boolean> retrying = new ThreadLocal<>();

  @Test(invocationCount = 2, threadPoolSize = 2)
  public void test_pooled_atr() {
    if (!Boolean.TRUE.equals(retrying.get())) {
      retrying.set(Boolean.TRUE);
      throw new AssertionError("transient failure on pooled invocation");
    }
    retrying.remove();
  }

  @Test(dependsOnMethods = "test_pooled_atr")
  public void test_following() {}
}
