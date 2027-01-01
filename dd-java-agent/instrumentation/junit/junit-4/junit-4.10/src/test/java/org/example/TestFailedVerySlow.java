package org.example;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TestFailedVerySlow {

  @Test
  public void test_failed() throws InterruptedException {
    Thread.sleep(2100);
    assertTrue(false);
  }
}
