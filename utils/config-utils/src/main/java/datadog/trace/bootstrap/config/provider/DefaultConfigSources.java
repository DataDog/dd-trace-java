package datadog.trace.bootstrap.config.provider;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.trace.api.config.GeneralConfig.API_KEY;
import static datadog.trace.api.config.GeneralConfig.APPLICATION_KEY;
import static datadog.trace.api.config.GeneralConfig.APP_KEY;
import static datadog.trace.api.config.GeneralConfig.CONFIGURATION_FILE;
import static datadog.trace.util.ConfigStrings.propertyNameToEnvironmentVariableName;
import static java.util.Arrays.asList;
import static java.util.Collections.unmodifiableList;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import datadog.config.source.ConfigSource;
import datadog.config.source.EnvironmentConfigSource;
import datadog.config.source.MapConfigSource;
import datadog.config.source.PropertiesConfigSource;
import datadog.config.source.SystemPropertiesConfigSource;
import datadog.trace.api.env.CapturedEnvironment;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.config.provider.StableConfigSource.StableConfig;
import datadog.trace.bootstrap.config.provider.civisibility.CiEnvironmentVariables;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.annotation.Nullable;

/**
 * Creates the standard chain of {@link ConfigSource}s, from the sources of {@link
 * ConfigProvider#createDefault()} and in the same order, highest precedence first:
 *
 * <ol>
 *   <li>the system properties, which never provide the API and application keys;
 *   <li>the stable configuration managed by fleet;
 *   <li>the CI environment variables, when there are some;
 *   <li>the environment variables;
 *   <li>the properties file named by {@code DD_TRACE_CONFIG}, when it exists;
 *   <li>the Datadog settings mapped from the OpenTelemetry ones;
 *   <li>the stable configuration managed by users;
 *   <li>the captured environment.
 * </ol>
 *
 * <p>It also creates the chain of {@link ConfigProvider#withPropertiesOverride(Properties)}, where
 * given properties override some of these sources.
 *
 * <p>Each source is a snapshot taken when the chain is created, and looks keys up by declaration
 * name, such as {@code DD_SERVICE}.
 *
 * <p>The sources report the ambiguous spellings of the system properties and of the properties file
 * to their diagnostics.
 */
public final class DefaultConfigSources {
  private static final List<String> REFUSED_SYSTEM_PROPERTIES =
      unmodifiableList(
          asList(
              propertyNameToEnvironmentVariableName(API_KEY),
              propertyNameToEnvironmentVariableName(APPLICATION_KEY),
              propertyNameToEnvironmentVariableName(APP_KEY)));
  private static final String CONFIGURATION_FILE_NAME =
      propertyNameToEnvironmentVariableName(CONFIGURATION_FILE);

  private DefaultConfigSources() {}

  /**
   * Creates the standard chain, ignoring the problems its sources find.
   *
   * @return the unmodifiable sources, highest precedence first
   */
  public static List<ConfigSource> create() {
    return create(ConfigDiagnostics.NO_OP);
  }

  /**
   * Creates the standard chain.
   *
   * @param diagnostics the receiver of the problems the sources find, such as ambiguous spellings
   * @return the unmodifiable sources, highest precedence first
   */
  public static List<ConfigSource> create(ConfigDiagnostics diagnostics) {
    return create(
        diagnostics,
        StableConfigSource.FLEET,
        StableConfigSource.LOCAL,
        CiEnvironmentVariables.getAll());
  }

  /**
   * Creates the standard chain over the given stable configuration and CI environment.
   *
   * @param diagnostics the receiver of the problems the sources find, such as ambiguous spellings
   * @param fleetStableConfig the stable configuration managed by fleet
   * @param localStableConfig the stable configuration managed by users
   * @param ciEnvironmentVariables the CI environment variables, or {@code null} if there are none
   * @return the unmodifiable sources, highest precedence first
   */
  @VisibleForTesting
  static List<ConfigSource> create(
      ConfigDiagnostics diagnostics,
      StableConfigSource fleetStableConfig,
      StableConfigSource localStableConfig,
      @Nullable Map<String, String> ciEnvironmentVariables) {
    ConfigSource systemProperties =
        new SystemPropertiesConfigSource(REFUSED_SYSTEM_PROPERTIES, diagnostics);
    ConfigSource environment = new EnvironmentConfigSource();
    Properties configurationFile = configurationFile(systemProperties, environment);
    List<ConfigSource> sources = new ArrayList<>();
    sources.add(systemProperties);
    sources.add(new StableConfigAdapter(fleetStableConfig));
    if (ciEnvironmentVariables != null) {
      sources.add(new MapConfigSource(ciEnvironmentVariables, ENV));
    }
    sources.add(environment);
    if (!configurationFile.isEmpty()) {
      sources.add(new PropertiesConfigSource(configurationFile, diagnostics));
    }
    sources.add(otelEnvironment(null));
    sources.add(new StableConfigAdapter(localStableConfig));
    sources.add(capturedEnvironment());
    return unmodifiableList(sources);
  }

  /**
   * Creates the chain of {@link ConfigProvider#withPropertiesOverride(Properties)}, where the given
   * properties override some of the standard sources. Without a properties file named by {@code
   * DD_TRACE_CONFIG}, highest precedence first:
   *
   * <ol>
   *   <li>the system properties, which never provide the API and application keys;
   *   <li>the stable configuration managed by fleet;
   *   <li>the environment variables;
   *   <li>the given properties;
   *   <li>the Datadog settings mapped from the OpenTelemetry ones;
   *   <li>the stable configuration managed by users;
   *   <li>the captured environment.
   * </ol>
   *
   * <p>With a properties file, which the given properties can also name:
   *
   * <ol>
   *   <li>the given properties;
   *   <li>the system properties, which never provide the API and application keys;
   *   <li>the stable configuration managed by fleet;
   *   <li>the environment variables;
   *   <li>the properties file;
   *   <li>the Datadog settings mapped from the OpenTelemetry ones, which the file can also set;
   *   <li>the stable configuration managed by users;
   *   <li>the captured environment.
   * </ol>
   *
   * <p>Neither chain reads the CI environment variables.
   *
   * @param properties the overriding properties, keyed by property name such as {@code service}
   * @param diagnostics the receiver of the problems the sources find, such as ambiguous spellings
   * @return the unmodifiable sources, highest precedence first
   */
  public static List<ConfigSource> withPropertiesOverride(
      Properties properties, ConfigDiagnostics diagnostics) {
    return withPropertiesOverride(
        properties, diagnostics, StableConfigSource.FLEET, StableConfigSource.LOCAL);
  }

  /**
   * Creates the chain of {@link ConfigProvider#withPropertiesOverride(Properties)} over the given
   * stable configuration.
   *
   * @param properties the overriding properties, keyed by property name such as {@code service}
   * @param diagnostics the receiver of the problems the sources find, such as ambiguous spellings
   * @param fleetStableConfig the stable configuration managed by fleet
   * @param localStableConfig the stable configuration managed by users
   * @return the unmodifiable sources, highest precedence first
   */
  @VisibleForTesting
  static List<ConfigSource> withPropertiesOverride(
      Properties properties,
      ConfigDiagnostics diagnostics,
      StableConfigSource fleetStableConfig,
      StableConfigSource localStableConfig) {
    ConfigSource provided = new MapConfigSource(byDeclarationName(properties), JVM_PROP);
    ConfigSource systemProperties =
        new SystemPropertiesConfigSource(REFUSED_SYSTEM_PROPERTIES, diagnostics);
    ConfigSource environment = new EnvironmentConfigSource();
    Properties configurationFile = configurationFile(systemProperties, environment, provided);
    List<ConfigSource> sources = new ArrayList<>();
    if (configurationFile.isEmpty()) {
      sources.add(systemProperties);
      sources.add(new StableConfigAdapter(fleetStableConfig));
      sources.add(environment);
      sources.add(provided);
      sources.add(otelEnvironment(null));
    } else {
      sources.add(provided);
      sources.add(systemProperties);
      sources.add(new StableConfigAdapter(fleetStableConfig));
      sources.add(environment);
      sources.add(new PropertiesConfigSource(configurationFile, diagnostics));
      sources.add(otelEnvironment(configurationFile));
    }
    sources.add(new StableConfigAdapter(localStableConfig));
    sources.add(capturedEnvironment());
    return unmodifiableList(sources);
  }

  /**
   * Loads the properties file named by {@code DD_TRACE_CONFIG}.
   *
   * @param lookups the sources read for the name of the file, in order
   * @return the properties of the file, which are empty if no file is named or it does not exist
   */
  private static Properties configurationFile(ConfigSource... lookups) {
    for (ConfigSource lookup : lookups) {
      String path = lookup.get(CONFIGURATION_FILE_NAME);
      if (path != null) {
        return path.isEmpty() ? new Properties() : ConfigProvider.loadConfigurationFile(path);
      }
    }
    return new Properties();
  }

  /**
   * Returns the Datadog settings mapped from the OpenTelemetry ones.
   *
   * @param datadogConfigFile the properties file that can also set OpenTelemetry settings, or
   *     {@code null} to read them from the system properties and environment variables only
   * @return the source over the mapped settings
   */
  private static ConfigSource otelEnvironment(@Nullable Properties datadogConfigFile) {
    // Quiet: ConfigProvider also reads these settings and reports their problems and metrics.
    // TODO(CFG-15) Report from here once ConfigProvider is removed.
    OtelEnvironmentConfigSource otelEnvironment =
        new OtelEnvironmentConfigSource(datadogConfigFile, false);
    return new MapConfigSource(
        byDeclarationName(otelEnvironment.getDatadogSettings()), otelEnvironment.origin());
  }

  /**
   * Adapts the captured environment.
   *
   * @return the source over the captured environment
   */
  private static ConfigSource capturedEnvironment() {
    return new MapConfigSource(byDeclarationName(CapturedEnvironment.get().getProperties()), ENV);
  }

  /**
   * Re-keys settings by declaration name, as the environment variables source of {@link
   * ConfigProvider} names them.
   *
   * @param settings the settings, keyed by Datadog property name, such as {@code service}
   * @return the settings, keyed by declaration name, such as {@code DD_SERVICE}
   */
  private static Map<String, String> byDeclarationName(Map<String, String> settings) {
    Map<String, String> values = new HashMap<>();
    for (Map.Entry<String, String> setting : settings.entrySet()) {
      values.put(propertyNameToEnvironmentVariableName(setting.getKey()), setting.getValue());
    }
    return values;
  }

  /**
   * Re-keys properties by declaration name, ignoring the entries that are not strings, as {@link
   * Properties#getProperty(String)} does.
   *
   * @param properties the properties, their defaults included, keyed by Datadog property name
   * @return the values, keyed by declaration name, such as {@code DD_SERVICE}
   */
  private static Map<String, String> byDeclarationName(Properties properties) {
    Map<String, String> values = new HashMap<>();
    for (String name : properties.stringPropertyNames()) {
      values.put(propertyNameToEnvironmentVariableName(name), properties.getProperty(name));
    }
    return values;
  }

  /** A stable configuration source, whose file is already keyed by declaration name. */
  private static final class StableConfigAdapter implements ConfigSource {
    private final StableConfig config;
    private final ConfigOrigin origin;

    StableConfigAdapter(StableConfigSource source) {
      this.config = source.getConfig();
      this.origin = source.origin();
    }

    @Nullable
    @Override
    public String get(String name) {
      return this.config.get(name);
    }

    @Override
    public ConfigOrigin origin() {
      return this.origin;
    }

    @Nullable
    @Override
    public String configId() {
      return this.config.getConfigId();
    }
  }
}
