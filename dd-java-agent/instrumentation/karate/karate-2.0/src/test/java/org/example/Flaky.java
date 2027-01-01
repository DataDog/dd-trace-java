package org.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

public class Flaky {

  private static int counter = 0;
  private static int efdCounter = 0;

  public static void flake() {
    assertTrue(++counter >= 3);
  }

  public static void resetEfd() {
    efdCounter = 0;
  }

  public static void failThenPass() {
    assertTrue(++efdCounter >= 2);
  }

  public static void passThenFail() {
    assertTrue(++efdCounter < 2);
  }

  public static int nextEfdAttempt() {
    return ++efdCounter;
  }

  public static void failVerySlow() throws InterruptedException {
    Thread.sleep(2100);
    assertTrue(false);
  }
}
