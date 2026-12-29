package datadog.config.source;

import datadog.config.ConfigOrigin;
import javax.annotation.Nullable;

/** A source of raw configuration values, looked up by declaration name. */
public interface ConfigSource {
  /**
   * Returns the raw value of a key.
   *
   * @param name the declaration name of the key, in environment variable form
   * @return the raw value, or {@code null} if this source does not set the key
   */
  @Nullable
  String get(String name);

  /**
   * Returns the origin of the values of this source.
   *
   * @return the origin reported to telemetry for the values of this source
   */
  ConfigOrigin origin();

  /**
   * Returns the stable configuration id of this source.
   *
   * @return the stable configuration id, or {@code null} if this source has none
   */
  @Nullable
  default String configId() {
    return null;
  }
}
