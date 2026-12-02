package datadog.trace.util;

import datadog.config.internal.ValueParsing;
import java.util.Locale;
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
}
