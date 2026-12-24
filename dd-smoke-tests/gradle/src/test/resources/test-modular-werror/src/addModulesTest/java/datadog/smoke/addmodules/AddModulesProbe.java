package datadog.smoke.addmodules;

import datadog.smoke.Calculator;

public class AddModulesProbe {
  public AddModulesProbe() {}

  public static int addThree(int a) {
    return Calculator.add(a, 3);
  }
}
