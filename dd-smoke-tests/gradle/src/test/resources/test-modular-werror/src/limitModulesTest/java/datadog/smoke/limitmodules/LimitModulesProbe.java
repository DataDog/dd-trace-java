package datadog.smoke.limitmodules;

import datadog.smoke.Calculator;

public class LimitModulesProbe {
  public LimitModulesProbe() {}

  public static int addFour(int a) {
    return Calculator.add(a, 4);
  }
}
