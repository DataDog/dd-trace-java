package datadog.trace.api.iast;

/** How IAST detects the vulnerabilities: the full detection lifts the detection limits. */
public enum IastDetectionMode {
  FULL,
  DEFAULT;

  /** The value of a detection limit that does not apply. */
  public static final int UNLIMITED = Integer.MIN_VALUE;
}
