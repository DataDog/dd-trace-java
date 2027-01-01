package org.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

public class Flaky {

  private static int counter = 0;
  private static int stepCounter = 0;
  private static int efdCounter = 0;

  // Fails the first two attempts, passes from the third onwards.
  public static void flake() {
    assertTrue(++counter >= 3);
  }

  public static void resetEfd() {
    efdCounter = 0;
  }

  public static int nextEfdAttempt() {
    return ++efdCounter;
  }

  public static void failThenPass() {
    assertTrue(++efdCounter >= 2);
  }

  public static void passThenFail() {
    assertTrue(++efdCounter < 2);
  }

  public static void failVerySlow() throws InterruptedException {
    Thread.sleep(2100);
    assertTrue(false);
  }

  // Same flaky behavior exposed as a value, for continueOnStepFailure scenarios that assert it in
  // several steps. Uses a separate counter because both helpers run in the same test JVM.
  public static boolean shouldPass() {
    return ++stepCounter >= 3;
  }
}
