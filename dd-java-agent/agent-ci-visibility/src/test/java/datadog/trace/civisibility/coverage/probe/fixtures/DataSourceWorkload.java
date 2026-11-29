package datadog.trace.civisibility.coverage.probe.fixtures;

/**
 * A test template's data source, pulled one row at a time, and what each row runs. A later pull
 * runs code that no earlier pull ran, in a class whose initializer runs then.
 */
public final class DataSourceWorkload {

  private DataSourceWorkload() {}

  /** Computes the argument of a row. */
  public static int pull(int row) {
    if (row == 0) {
      return first();
    }
    return LaterArguments.next(row);
  }

  private static int first() {
    int value = 1;
    return value + 1;
  }

  /** What a row runs with its argument. */
  public static int row(int argument) {
    int doubled = argument * 2;
    if (doubled > 4) {
      doubled -= 1;
    }
    return doubled;
  }

  /** First used by a later pull. */
  static final class LaterArguments {
    static final int BASE;

    static {
      int base = 40;
      BASE = base + 2;
    }

    private LaterArguments() {}

    static int next(int row) {
      int value = BASE + row;
      return value;
    }
  }
}
