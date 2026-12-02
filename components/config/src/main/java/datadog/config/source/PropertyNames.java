package datadog.config.source;

import static java.util.Locale.ROOT;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/** Indexes property-style names, such as {@code dd.some.key}, by declaration name. */
final class PropertyNames {
  private static final String DD_PREFIX = "DD_";
  private static final String OTEL_PREFIX = "OTEL_";

  private PropertyNames() {}

  /**
   * Indexes property values by declaration name. When several property names give the same
   * declaration name, the first in lexicographic order wins and each other one is reported as an
   * ambiguous spelling.
   *
   * @param properties the property values, keyed by property name
   * @param prefixedOnly whether only {@code dd.*} and {@code otel.*} property names count
   * @param refusedNames the declaration names never indexed
   * @param origin the origin of the source, for diagnostics
   * @param diagnostics the receiver of ambiguous spellings
   * @return the property values, keyed by declaration name
   */
  static Map<String, String> index(
      Map<String, String> properties,
      boolean prefixedOnly,
      Set<String> refusedNames,
      ConfigOrigin origin,
      ConfigDiagnostics diagnostics) {
    String[] propertyNames = properties.keySet().toArray(new String[0]);
    Arrays.sort(propertyNames);
    Map<String, String> values = new HashMap<>();
    Map<String, String> usedProperties = new HashMap<>();
    for (String propertyName : propertyNames) {
      String value = properties.get(propertyName);
      String name;
      if (value == null
          || (name = toDeclarationName(propertyName, prefixedOnly)) == null
          || refusedNames.contains(name)) {
        continue;
      }
      String usedProperty = usedProperties.putIfAbsent(name, propertyName);
      if (usedProperty == null) {
        values.put(name, value);
      } else {
        diagnostics.ambiguousSpelling(name, origin, usedProperty, propertyName);
      }
    }
    return values;
  }

  /**
   * Returns the declaration name of a property name. Separators ({@code .}, {@code -}, {@code _})
   * and case do not matter: {@code dd.some-key}, {@code dd.some.key} and {@code DD_SOME_KEY} all
   * give {@code DD_SOME_KEY}.
   *
   * @param propertyName the property name
   * @param prefixedOnly whether a property name without a {@code dd} or {@code otel} prefix has no
   *     declaration name, rather than one with the {@code DD_} prefix added
   * @return the declaration name, or {@code null} if the property name does not count
   */
  @Nullable
  static String toDeclarationName(String propertyName, boolean prefixedOnly) {
    String name = propertyName.replace('.', '_').replace('-', '_').toUpperCase(ROOT);
    if (name.startsWith(DD_PREFIX) || name.startsWith(OTEL_PREFIX)) {
      return name;
    }
    return prefixedOnly ? null : DD_PREFIX + name;
  }
}
