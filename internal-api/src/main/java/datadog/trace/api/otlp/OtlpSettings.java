package datadog.trace.api.otlp;

import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Checks the numeric OpenTelemetry settings, replacing the invalid ones by their default. */
final class OtlpSettings {
  private static final Logger log = LoggerFactory.getLogger(OtlpSettings.class);

  private OtlpSettings() {}

  /**
   * Returns a value that must not be negative, or its default if it is.
   *
   * @param setting the description of the setting, for the warning
   * @param value the value
   * @param defaultValue the default of the setting
   * @return the value, or the default if the value is negative
   */
  static int nonNegative(String setting, int value, int defaultValue) {
    if (value < 0) {
      log.warn("Invalid {}: {}. The value must be positive", setting, value);
      return defaultValue;
    }
    return value;
  }

  /**
   * Returns a value that must be positive, or its default if it is not.
   *
   * @param setting the description of the setting, for the warning
   * @param value the value
   * @param defaultValue the default of the setting
   * @return the value, or the default if the value is zero or negative
   */
  static int positive(String setting, int value, int defaultValue) {
    if (value <= 0) {
      log.warn("Invalid {}: {}. The value must be positive", setting, value);
      return defaultValue;
    }
    return value;
  }

  /**
   * Returns the OTLP export timeout, which defaults to the overall export timeout, capped by the
   * default of the latter.
   *
   * @param setting the description of the setting, for the warning
   * @param configured the configured OTLP timeout, or {@code null} if unset
   * @param exportTimeout the overall export timeout
   * @param defaultExportTimeout the default of the overall export timeout
   * @return the OTLP timeout, in milliseconds
   */
  static int otlpTimeout(
      String setting, @Nullable Integer configured, int exportTimeout, int defaultExportTimeout) {
    int defaultTimeout = Math.min(exportTimeout, defaultExportTimeout);
    return configured == null ? defaultTimeout : nonNegative(setting, configured, defaultTimeout);
  }
}
