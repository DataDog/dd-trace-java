package datadog.config.internal;

import datadog.config.ConfigOrigin;
import datadog.config.source.ConfigSource;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;

/** Creates the sources of the tests. */
public final class TestSources {
  private TestSources() {}

  /**
   * Creates a source from name and value pairs, skipping {@code null} values.
   *
   * @param origin the origin of the source
   * @param namesAndValues the declaration names, each followed by its value or {@code null}
   * @return the source, without configuration id
   */
  public static ConfigSource source(ConfigOrigin origin, @Nullable String... namesAndValues) {
    return new MapSource(origin, null, namesAndValues);
  }

  /**
   * Creates a stable configuration source from name and value pairs, skipping {@code null} values.
   *
   * @param origin the origin of the source
   * @param configId the configuration id of the source
   * @param namesAndValues the declaration names, each followed by its value or {@code null}
   * @return the source
   */
  public static ConfigSource stableSource(
      ConfigOrigin origin, String configId, @Nullable String... namesAndValues) {
    return new MapSource(origin, configId, namesAndValues);
  }

  private static final class MapSource implements ConfigSource {
    private final Map<String, String> values = new HashMap<>();
    private final ConfigOrigin origin;
    @Nullable private final String configId;

    MapSource(ConfigOrigin origin, @Nullable String configId, @Nullable String... namesAndValues) {
      this.origin = origin;
      this.configId = configId;
      for (int i = 0; i < namesAndValues.length; i += 2) {
        if (namesAndValues[i + 1] != null) {
          this.values.put(namesAndValues[i], namesAndValues[i + 1]);
        }
      }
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

    @Nullable
    @Override
    public String configId() {
      return this.configId;
    }
  }
}
