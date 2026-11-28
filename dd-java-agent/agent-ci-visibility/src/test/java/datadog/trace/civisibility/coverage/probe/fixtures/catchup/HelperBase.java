package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

import datadog.trace.civisibility.coverage.probe.fixtures.catchup.excluded.ExcludedBase;

/** A superclass of a helper, with code, that loads with the helper. */
public abstract class HelperBase extends ExcludedBase {
  private int calls;

  protected HelperBase() {
    calls = 1;
  }

  public int base(int value) {
    calls++;
    if (value > 0) {
      return value * calls;
    }
    return -value;
  }
}
