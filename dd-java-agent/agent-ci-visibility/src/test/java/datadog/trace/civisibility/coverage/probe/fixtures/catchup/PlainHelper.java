package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

/** Stands for a helper class whose only supertype that can get probes has no code. */
public final class PlainHelper implements PlainInterface {
  @Override
  public int plain() {
    return 1;
  }
}
