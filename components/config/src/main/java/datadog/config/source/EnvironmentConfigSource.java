package datadog.config.source;

import static datadog.config.ConfigOrigin.ENV;
import static java.lang.String.CASE_INSENSITIVE_ORDER;

import datadog.config.ConfigOrigin;
import datadog.environment.EnvironmentVariables;
import datadog.environment.OperatingSystem;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * A source over a snapshot of the environment variables, taken at construction, with values from
 * {@link ConfigOrigin#ENV}. Keys are looked up by their exact name, ignoring case on Windows as
 * {@link System#getenv(String)} does.
 */
public final class EnvironmentConfigSource implements ConfigSource {
  private final Map<String, String> values;

  /** Creates a source from the current environment variables. */
  public EnvironmentConfigSource() {
    this(EnvironmentVariables.getAll(), OperatingSystem.isWindows());
  }

  /**
   * Creates a source from the given environment variables.
   *
   * @param variables the environment variables, by name
   * @param caseInsensitive whether names are looked up ignoring case
   */
  EnvironmentConfigSource(Map<String, String> variables, boolean caseInsensitive) {
    if (caseInsensitive) {
      Map<String, String> values = new TreeMap<>(CASE_INSENSITIVE_ORDER);
      values.putAll(variables);
      this.values = values;
    } else {
      this.values = variables;
    }
  }

  @Nullable
  @Override
  public String get(String name) {
    return this.values.get(name);
  }

  @Override
  public ConfigOrigin origin() {
    return ENV;
  }
}
