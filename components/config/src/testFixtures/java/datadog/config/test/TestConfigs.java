package datadog.config.test;

import static datadog.config.ConfigOrigin.CODE;
import static java.util.Collections.emptyList;

import datadog.config.Config;
import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigReporter;
import datadog.config.source.ConfigSource;
import datadog.config.source.EnvironmentConfigSource;
import datadog.config.source.MapConfigSource;
import datadog.config.source.SystemPropertiesConfigSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Builds {@link Config}s for tests. They read the values set by the test, from a source of origin
 * {@link datadog.config.ConfigOrigin#CODE}, and neither system properties nor environment variables
 * unless asked: tests using them can run in parallel in one JVM.
 *
 * <pre>{@code
 * ExampleConfig config = TestConfigs.create(EXAMPLE_CONFIG_DESC, "DD_EXAMPLE_TIMEOUT", "5");
 * }</pre>
 */
public final class TestConfigs {
  private TestConfigs() {}

  /**
   * Creates a group from a few values, with no telemetry. Keys not set read as their declared
   * default.
   *
   * @param key the key of the group, such as {@code EXAMPLE_CONFIG_DESC}
   * @param namesAndValues the declaration name of each key, each followed by its raw value
   * @param <G> the type of the group
   * @return the group
   * @throws IllegalArgumentException if a name has no value
   */
  public static <G> G create(ConfigGroupKey<G> key, String... namesAndValues) {
    if (namesAndValues.length % 2 != 0) {
      throw new IllegalArgumentException(
          "Expected names each followed by a value, got " + namesAndValues.length + " strings");
    }
    Builder builder = builder();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      builder.set(namesAndValues[i], namesAndValues[i + 1]);
    }
    return builder.build().load(key);
  }

  /**
   * Starts a runtime config with no value, no telemetry and no diagnostics.
   *
   * @return a builder of a config
   */
  public static Builder builder() {
    return new Builder();
  }

  /** Builds a test {@link Config}. */
  public static final class Builder {
    private final Map<String, String> values = new HashMap<>();
    private ConfigReporter reporter = ConfigReporter.NO_OP;
    private ConfigDiagnostics diagnostics = ConfigDiagnostics.NO_OP;
    private boolean buildTime;
    private boolean processSources;

    private Builder() {}

    /**
     * Sets the raw value of a key, replacing the one set before.
     *
     * @param name the declaration name of the key, such as {@code DD_SITE}
     * @param value the raw value, or {@code null} to leave the key unset
     * @return this builder
     */
    public Builder set(String name, @Nullable String value) {
      this.values.put(name, value);
      return this;
    }

    /**
     * Sets the receiver of configuration telemetry, such as a {@link RecordingConfigReporter}.
     *
     * @param reporter the reporter
     * @return this builder
     */
    public Builder reporter(ConfigReporter reporter) {
      this.reporter = reporter;
      return this;
    }

    /**
     * Sets the receiver of configuration problems, such as invalid values.
     *
     * @param diagnostics the diagnostics
     * @return this builder
     */
    public Builder diagnostics(ConfigDiagnostics diagnostics) {
      this.diagnostics = diagnostics;
      return this;
    }

    /**
     * Makes the config a build-time one, as in the native image builder: the groups it creates
     * throw when code reads their runtime keys.
     *
     * @return this builder
     */
    public Builder buildTime() {
      this.buildTime = true;
      return this;
    }

    /**
     * Also reads the system properties, then the environment variables, after the values set by the
     * test.
     *
     * @return this builder
     */
    public Builder withProcessSources() {
      this.processSources = true;
      return this;
    }

    /**
     * Builds the config.
     *
     * @return the config
     */
    public Config build() {
      List<ConfigSource> sources = new ArrayList<>();
      sources.add(new MapConfigSource(this.values, CODE));
      if (this.processSources) {
        sources.add(new SystemPropertiesConfigSource(emptyList(), this.diagnostics));
        sources.add(new EnvironmentConfigSource());
      }
      Config.Builder config =
          Config.builder().sources(sources).reporter(this.reporter).diagnostics(this.diagnostics);
      if (this.buildTime) {
        config.buildTime();
      }
      return config.build();
    }
  }
}
