package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

/** The class whose transform injects the helpers. */
public final class Trigger {
  private Trigger() {}

  public static int run(int value) {
    int next = value + 1;
    return next;
  }
}
