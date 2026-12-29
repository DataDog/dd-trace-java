package datadog.trace.api;

import java.util.Locale;

/** The way the tracer runs, selected with {@code DD_SDK_MODE}. */
public enum SdkMode {
  /** The Datadog tracer, with its own settings and defaults. */
  DATADOG("datadog"),
  /** The tracer runs as an OpenTelemetry SDK, with OpenTelemetry defaults. */
  OTEL("otel");

  private static final String OTEL_ALIAS = "opentelemetry";

  private final String configValue;

  SdkMode(String configValue) {
    this.configValue = configValue;
  }

  /**
   * Parses a configured mode, ignoring case and surrounding whitespace.
   *
   * @return the mode, {@link #DATADOG} for an empty value, or {@code null} when the value is
   *     invalid
   */
  public static SdkMode parse(String value) {
    if (value == null) {
      return DATADOG;
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty() || normalized.equals(DATADOG.configValue)) {
      return DATADOG;
    }
    if (normalized.equals(OTEL.configValue) || normalized.equals(OTEL_ALIAS)) {
      return OTEL;
    }
    return null;
  }

  /** Returns the canonical configuration value, as reported in logs and telemetry. */
  public String configValue() {
    return configValue;
  }
}
