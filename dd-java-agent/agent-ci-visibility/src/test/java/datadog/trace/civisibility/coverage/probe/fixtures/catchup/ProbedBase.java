package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

/** A superclass of a helper that loads, with probes, before the helper. */
public abstract class ProbedBase {
  public int probed(int value) {
    int sum = value + 3;
    return sum;
  }
}
