package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

/** Stands for application code that an eager helper's initializer runs, inside the injection. */
public final class EagerHelperCallee {
  private EagerHelperCallee() {}

  public static int run(int value) {
    int doubled = value * 2;
    return doubled;
  }
}
