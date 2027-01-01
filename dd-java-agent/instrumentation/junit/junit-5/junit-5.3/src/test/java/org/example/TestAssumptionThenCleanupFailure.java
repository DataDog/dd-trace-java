package org.example;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

public class TestAssumptionThenCleanupFailure {

  @AfterEach
  void cleanup() {
    throw new IllegalStateException("cleanup failed");
  }

  @Test
  public void test_assumption_then_cleanup_failure() {
    assumeTrue(false, "assumption failed");
  }
}
