package org.example;

import org.junit.jupiter.api.Test;
import org.opentest4j.TestAbortedException;

public class TestAssumptionSubclassSlow {

  public static class CustomTestAbortedException extends TestAbortedException {
    public CustomTestAbortedException(String message) {
      super(message);
    }
  }

  @Test
  public void test_aborted_subclass_slow() throws InterruptedException {
    Thread.sleep(2100);
    throw new CustomTestAbortedException("custom abort after slow execution");
  }
}
