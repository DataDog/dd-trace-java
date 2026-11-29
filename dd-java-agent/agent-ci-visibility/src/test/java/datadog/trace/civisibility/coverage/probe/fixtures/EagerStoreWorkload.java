package datadog.trace.civisibility.coverage.probe.fixtures;

/**
 * Methods whose code stops or pauses at a known line, for the tests of where probes are stored.
 * Each statement is on a line of its own, and the class has no initializer.
 */
public final class EagerStoreWorkload {

  public static int sink;

  private EagerStoreWorkload() {}

  /** Throws at its second line when {@code values} has fewer than four elements. */
  public static int throwsInRun(int[] values) {
    int length = values.length;
    int fourth = values[3];
    sink = length + fourth;
    return sink;
  }

  /** Runs {@code call} at its second line, in the same block as the lines around it. */
  public static int callsInRun(Runnable call) {
    int before = sink + 1;
    call.run();
    sink = before + 1;
    return sink;
  }

  /**
   * Skips its third line when {@code values} has fewer than three elements, and throws at its
   * fourth when it has fewer than four.
   */
  public static int branchesInRun(int[] values) {
    int length = values.length;
    if (length > 2) {
      sink = values[2];
    }
    sink += values[3];
    return sink;
  }
}
