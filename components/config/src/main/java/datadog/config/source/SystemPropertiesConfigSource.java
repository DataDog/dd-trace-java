package datadog.config.source;

import static datadog.config.ConfigOrigin.JVM_PROP;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import datadog.environment.SystemProperties;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * A source over a snapshot of the {@code dd.*} and {@code otel.*} system properties, taken at
 * construction, with values from {@link ConfigOrigin#JVM_PROP}.
 *
 * <p>The system properties are indexed by declaration name: separators ({@code .}, {@code -},
 * {@code _}) and case do not matter, so {@code dd.some-key} and {@code dd.some.key} both set {@code
 * DD_SOME_KEY}. When several system properties set the same key, the first in lexicographic order
 * wins and the others are reported as {@linkplain ConfigDiagnostics#ambiguousSpelling ambiguous
 * spellings}.
 */
public final class SystemPropertiesConfigSource implements ConfigSource {
  private final Map<String, String> values;

  /**
   * Creates a source from the current system properties.
   *
   * @param refusedNames the declaration names this source never provides, whatever the spelling of
   *     their system property
   */
  public SystemPropertiesConfigSource(Collection<String> refusedNames) {
    this(refusedNames, ConfigDiagnostics.NO_OP);
  }

  /**
   * Creates a source from the current system properties.
   *
   * @param refusedNames the declaration names this source never provides, whatever the spelling of
   *     their system property
   * @param diagnostics the receiver of ambiguous spellings
   */
  public SystemPropertiesConfigSource(
      Collection<String> refusedNames, ConfigDiagnostics diagnostics) {
    this.values =
        PropertyNames.index(
            SystemProperties.asStringMap(),
            true,
            new HashSet<>(refusedNames),
            JVM_PROP,
            diagnostics);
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
