package datadog.trace.civisibility.coverage.probe.fixtures.catchup.excluded;

/** A superclass of a helper that the filter of the tests leaves without probes. */
public abstract class ExcludedBase {
  protected int created;

  protected ExcludedBase() {
    created = 1;
  }
}
