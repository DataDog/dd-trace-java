package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

/** An interface of a helper, with a default method, that loads with the helper. */
public interface HelperInterface {
  default int twice(int value) {
    int doubled = value * 2;
    return doubled;
  }
}
