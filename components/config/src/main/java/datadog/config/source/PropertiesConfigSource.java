package datadog.config.source;

import static datadog.config.ConfigOrigin.JVM_PROP;
import static java.util.Collections.emptySet;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import datadog.config.internal.PropertyNames;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import javax.annotation.Nullable;

/**
 * A source over {@link Properties}, such as a configuration file, with values from {@link
 * ConfigOrigin#JVM_PROP}.
 *
 * <p>The properties are indexed once, at construction, by declaration name. Only property names
 * with a {@code dd} or {@code otel} prefix count: {@code dd.some.key} sets {@code DD_SOME_KEY} and
 * {@code some.key} is ignored. Separators ({@code .}, {@code -}, {@code _}) and case do not matter,
 * so {@code dd.some-key} and {@code dd.some.key} both set {@code DD_SOME_KEY}. When several
 * property names set the same key, the first in lexicographic order wins and the others are
 * reported as {@linkplain ConfigDiagnostics#ambiguousSpelling ambiguous spellings}.
 */
public final class PropertiesConfigSource implements ConfigSource {
  private final Map<String, String> values;

  /**
   * Creates a source from the current content of properties.
   *
   * @param properties the properties, their defaults included
   */
  public PropertiesConfigSource(Properties properties) {
    this(properties, ConfigDiagnostics.NO_OP);
  }

  /**
   * Creates a source from the current content of properties.
   *
   * @param properties the properties, their defaults included
   * @param diagnostics the receiver of ambiguous spellings
   */
  public PropertiesConfigSource(Properties properties, ConfigDiagnostics diagnostics) {
    Map<String, String> entries = new HashMap<>();
    for (String propertyName : properties.stringPropertyNames()) {
      entries.put(propertyName, properties.getProperty(propertyName));
    }
    this.values = PropertyNames.index(entries, emptySet(), JVM_PROP, diagnostics);
  }

  @Nullable
  @Override
  public String get(String name) {
    return this.values.get(name);
  }

  @Override
  public ConfigOrigin origin() {
    return JVM_PROP;
  }
}
