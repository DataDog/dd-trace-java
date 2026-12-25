package org.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class TestFailedVerySlow {

  @Test
  public void test_failed() throws InterruptedException {
    Thread.sleep(2100);
    assertTrue(false);
  }
}
