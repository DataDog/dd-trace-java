package org.example;

import static org.testng.Assert.assertTrue;

import org.testng.annotations.Test;

public class TestFailedVerySlow {

  @Test
  public void test_failed() throws InterruptedException {
    Thread.sleep(2100);
    assertTrue(false);
  }
}
