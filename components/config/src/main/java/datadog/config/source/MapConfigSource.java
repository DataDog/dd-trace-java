package datadog.config.source;

import datadog.config.ConfigOrigin;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;

/** A source over a copy of a map keyed by declaration names. */
public final class MapConfigSource implements ConfigSource {
  private final Map<String, String> values;
  private final ConfigOrigin origin;

  /**
   * Creates a source from a copy of a map.
   *
   * @param values the raw values, keyed by declaration name
   * @param origin the origin of the values
   */
  public MapConfigSource(Map<String, String> values, ConfigOrigin origin) {
    this.values = new HashMap<>(values);
    this.origin = origin;
  }

  @Nullable
  @Override
  public String get(String name) {
    return this.values.get(name);
  }

  @Override
  public ConfigOrigin origin() {
    return this.origin;
  }
}
