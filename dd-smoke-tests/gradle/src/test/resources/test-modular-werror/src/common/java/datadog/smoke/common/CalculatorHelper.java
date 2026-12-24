package datadog.smoke.common;

import datadog.smoke.Calculator;

public class CalculatorHelper {
  public CalculatorHelper() {}

  public static int addOne(int a) {
    return Calculator.add(a, 1);
  }
}
