package datadog.trace.util;

import datadog.config.internal.ValueParsing;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nonnull;

public final class ConfigStrings {

  private ConfigStrings() {}

  public static String toEnvVar(String string) {
    return string.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
  }

  public static String toEnvVarLowerCase(String string) {
    return string.replace('.', '_').replace('-', '_').toLowerCase(Locale.ROOT);
  }

  /**
   * Converts the property name, e.g. 'service.name' into a public environment variable name, e.g.
   * `DD_SERVICE_NAME`.
   *
   * @param setting The setting name, e.g. `service.name`
   * @return The public facing environment variable name
   */
  @Nonnull
  public static String propertyNameToEnvironmentVariableName(final String setting) {
    return "DD_" + toEnvVar(setting);
  }

  /**
   * Converts a config key to its canonical {@code DD_} or {@code OTEL_} environment-variable form.
   *
   * @param key The config key in any form
   * @return The canonical environment variable name
   */
  @Nonnull
  public static String toCanonicalEnvVar(final String key) {
    if (key.startsWith("otel.") || key.startsWith("OTEL_")) {
      return toEnvVar(key);
    }
    final String env = toEnvVar(key);
    return env.startsWith("DD_") ? env : "DD_" + env;
  }

  /**
   * Converts the property name, e.g. 'service.name' into a public system property name, e.g.
   * `dd.service.name`.
   *
   * @param setting The setting name, e.g. `service.name`
   * @return The public facing system property name
   */
  @Nonnull
  public static String propertyNameToSystemPropertyName(final String setting) {
    return "dd." + setting;
  }

  @Nonnull
  public static String normalizedHeaderTag(String str) {
    return ValueParsing.normalizedHeaderTag(str);
  }

  /**
   * Splits a value into its distinct items, in order. Items are separated by commas and, when
   * asked, by whitespace. Items of a single character are dropped.
   *
   * @param value the value to split
   * @param splitOnWhitespace whether whitespace also separates items
   * @return the unmodifiable items
   */
  @Nonnull
  public static Set<String> parseSetOfItems(String value, boolean splitOnWhitespace) {
    Set<String> result = new LinkedHashSet<>();
    int start = 0;
    int i = 0;
    for (; i < value.length(); ++i) {
      char c = value.charAt(i);
      if (c == ',' || (splitOnWhitespace && Character.isWhitespace(c))) {
        if (i - start - 1 > 0) {
          result.add(value.substring(start, i));
        }
        start = i + 1;
      }
    }
    if (i - start - 1 > 0) {
      result.add(value.substring(start));
    }
    return Collections.unmodifiableSet(result);
  }
}
