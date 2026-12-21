package datadog.smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.smoke.common.CalculatorHelper;
import org.junit.jupiter.api.Test;

class TestSucceed {
  @Test
  void test_add() {
    assertEquals(3, CalculatorHelper.addOne(2));
  }
}
