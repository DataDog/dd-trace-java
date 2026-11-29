package datadog.trace.civisibility.coverage.probe.fixtures.catchup;

import java.io.Serializable;

/** Stands for a helper class that the tracer injects. */
public final class Helper extends HelperBase
    implements HelperInterface, PlainInterface, Serializable {
  private static final long serialVersionUID = 1L;

  @Override
  public int plain() {
    return base(2) + twice(3);
  }
}
