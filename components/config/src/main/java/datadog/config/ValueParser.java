package datadog.config;

/**
 * Converts a raw configuration value to a type that the built-in conversions do not cover.
 *
 * @param <T> the type of the converted value
 */
@FunctionalInterface
public interface ValueParser<T> {
  /**
   * Converts a raw value. The converted value is shared by every reader of the key, on every
   * thread, so it must be immutable.
   *
   * @param value the raw value
   * @return the converted value
   * @throws IllegalArgumentException if the raw value is invalid; any runtime exception marks the
   *     value invalid
   */
  T parse(String value);
}
