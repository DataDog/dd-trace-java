package datadog.trace.bootstrap.config.provider;

import static datadog.config.ConfigOrigin.FLEET_STABLE_CONFIG;
import static datadog.config.ConfigOrigin.LOCAL_STABLE_CONFIG;
import static datadog.config.Resolution.MERGE;
import static datadog.config.internal.Conversion.BOOLEAN;
import static datadog.config.internal.Conversion.DOUBLE;
import static datadog.config.internal.Conversion.INTEGER;
import static datadog.config.internal.Conversion.LIST;
import static datadog.config.internal.Conversion.STRING;
import static datadog.config.internal.Conversion.map;
import static datadog.config.internal.MapFormat.KEY_VALUE;
import static datadog.trace.api.config.GeneralConfig.API_KEY;
import static datadog.trace.api.config.GeneralConfig.APPLICATION_KEY;
import static datadog.trace.api.config.GeneralConfig.APP_KEY;
import static datadog.trace.api.config.GeneralConfig.ENV;
import static datadog.trace.api.config.GeneralConfig.TAGS;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_ENABLED;
import static datadog.trace.bootstrap.config.provider.ConfigTestFiles.missingStableConfig;
import static datadog.trace.bootstrap.config.provider.ConfigTestFiles.propertiesFile;
import static datadog.trace.bootstrap.config.provider.ConfigTestFiles.stableConfig;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectEnvConfig;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static datadog.trace.util.ConfigStrings.propertyNameToEnvironmentVariableName;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import datadog.config.ConfigReporter;
import datadog.config.internal.ConfigResolver;
import datadog.config.internal.KeySpec;
import datadog.trace.api.ConfigCollector;
import datadog.trace.api.ConfigSetting;
import datadog.trace.api.env.CapturedEnvironment;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

/**
 * Checks that the config component resolves, over {@link DefaultConfigSources}, the values that
 * {@link ConfigProvider#createDefault()} and {@link ConfigProvider#withPropertiesOverride} read
 * from the same inputs.
 */
@ExtendWith({WithConfigExtension.class, CapturedEnvironmentExtension.class})
class DefaultConfigSourcesParityTest {
  @TempDir Path tempDir;

  @TableTest({
    "scenario            | sources                                            | value    | origin              | configId",
    "system properties   | [sys, fleet, ci, env, file, otel, local, captured] | sys      | JVM_PROP            |         ",
    "fleet stable config | [fleet, ci, env, file, otel, local, captured]      | fleet    | FLEET_STABLE_CONFIG | fleet-id",
    "CI environment      | [ci, env, file, otel, local, captured]             | ci       | ENV                 |         ",
    "environment         | [env, file, otel, local, captured]                 | env      | ENV                 |         ",
    "properties file     | [file, otel, local, captured]                      | file     | JVM_PROP            |         ",
    "OpenTelemetry       | [otel, local, captured]                            | otel     | ENV                 |         ",
    "local stable config | [local, captured]                                  | local    | LOCAL_STABLE_CONFIG | local-id",
    "captured            | [captured]                                         | captured | ENV                 |         ",
    "no source           | []                                                 |          | DEFAULT             |         "
  })
  void resolvesSourcesInLegacyOrder(
      List<String> sources, String value, ConfigOrigin origin, String configId) throws IOException {
    if (sources.contains("sys")) {
      injectSysConfig("env", "sys");
    }
    if (sources.contains("env")) {
      injectEnvConfig("DD_ENV", "env");
    }
    if (sources.contains("file")) {
      injectSysConfig(
          "trace.config",
          propertiesFile(this.tempDir.resolve("dd.properties"), "dd.env=file").toString());
    }
    if (sources.contains("otel")) {
      injectSysConfig("trace.otel.enabled", "true");
      injectEnvConfig("OTEL_RESOURCE_ATTRIBUTES", "deployment.environment=otel", false);
    }
    if (sources.contains("captured")) {
      CapturedEnvironment.get().getProperties().put("env", "captured");
    }
    Inputs inputs =
        new Inputs(
            stableConfig(
                this.tempDir,
                FLEET_STABLE_CONFIG,
                "fleet-id",
                sources.contains("fleet") ? singletonMap("DD_ENV", "fleet") : emptyMap()),
            stableConfig(
                this.tempDir,
                LOCAL_STABLE_CONFIG,
                "local-id",
                sources.contains("local") ? singletonMap("DD_ENV", "local") : emptyMap()),
            sources.contains("ci") ? singletonMap("DD_ENV", "ci") : null);

    assertEnvResolution(inputs.legacyProvider(), inputs::resolver, value, origin, configId);
  }

  @TableTest({
    "scenario                    | file  | sources                                                  | value    | origin              | configId",
    "provided with file          | true  | [provided, sys, fleet, env, file, otel, local, captured] | provided | JVM_PROP            |         ",
    "system properties with file | true  | [sys, fleet, env, file, otel, local, captured]           | sys      | JVM_PROP            |         ",
    "fleet with file             | true  | [fleet, env, file, otel, local, captured]                | fleet    | FLEET_STABLE_CONFIG | fleet-id",
    "environment with file       | true  | [env, file, otel, local, captured]                       | env      | ENV                 |         ",
    "properties file             | true  | [file, otel, local, captured]                            | file     | JVM_PROP            |         ",
    "OpenTelemetry with file     | true  | [otel, local, captured]                                  | otel     | ENV                 |         ",
    "local with file             | true  | [local, captured]                                        | local    | LOCAL_STABLE_CONFIG | local-id",
    "captured with file          | true  | [captured]                                               | captured | ENV                 |         ",
    "no source with file         | true  | []                                                       |          | DEFAULT             |         ",
    "system properties           | false | [sys, fleet, env, provided, otel, local, captured]       | sys      | JVM_PROP            |         ",
    "fleet                       | false | [fleet, env, provided, otel, local, captured]            | fleet    | FLEET_STABLE_CONFIG | fleet-id",
    "environment                 | false | [env, provided, otel, local, captured]                   | env      | ENV                 |         ",
    "provided                    | false | [provided, otel, local, captured]                        | provided | JVM_PROP            |         ",
    "OpenTelemetry               | false | [otel, local, captured]                                  | otel     | ENV                 |         ",
    "local                       | false | [local, captured]                                        | local    | LOCAL_STABLE_CONFIG | local-id",
    "captured                    | false | [captured]                                               | captured | ENV                 |         ",
    "no source                   | false | []                                                       |          | DEFAULT             |         "
  })
  void resolvesOverrideSourcesInLegacyOrder(
      boolean file, List<String> sources, String value, ConfigOrigin origin, String configId)
      throws IOException {
    Properties provided = new Properties();
    if (sources.contains("provided")) {
      provided.setProperty("env", "provided");
    }
    if (file) {
      provided.setProperty(
          "trace.config",
          propertiesFile(
                  this.tempDir.resolve("dd.properties"),
                  sources.contains("file") ? "dd.env=file" : "dd.version=file")
              .toString());
    }
    if (sources.contains("sys")) {
      injectSysConfig("env", "sys");
    }
    if (sources.contains("env")) {
      injectEnvConfig("DD_ENV", "env");
    }
    if (sources.contains("otel")) {
      injectSysConfig("trace.otel.enabled", "true");
      injectEnvConfig("OTEL_RESOURCE_ATTRIBUTES", "deployment.environment=otel", false);
    }
    if (sources.contains("captured")) {
      CapturedEnvironment.get().getProperties().put("env", "captured");
    }
    Inputs inputs =
        new Inputs(
            stableConfig(
                this.tempDir,
                FLEET_STABLE_CONFIG,
                "fleet-id",
                sources.contains("fleet") ? singletonMap("DD_ENV", "fleet") : emptyMap()),
            stableConfig(
                this.tempDir,
                LOCAL_STABLE_CONFIG,
                "local-id",
                sources.contains("local") ? singletonMap("DD_ENV", "local") : emptyMap()),
            null);

    assertEnvResolution(
        inputs.legacyOverrideProvider(provided),
        reporter -> inputs.overrideResolver(provided, reporter),
        value,
        origin,
        configId);
  }

  @TableTest({
    "scenario                       | file  | type   | key              | aliases      | expected                     ",
    "API key over system properties | true  | apiKey | api-key          | []           | provided-api-key             ",
    "API key under environment      | false | apiKey | api-key          | []           | env-api-key                  ",
    "alias over environment         | true  | int    | trace.agent.port | [agent.port] | 3333                         ",
    "alias under environment        | false | int    | trace.agent.port | [agent.port] | 1111                         ",
    "map merged with file           | true  | map    | tags             | []           | '{a=sys, b=provided, c=file}'",
    "map merged without file        | false | map    | tags             | []           | '{a=sys, b=env}'             ",
    "non-string property ignored    | false | string | version          | []           |                              "
  })
  @WithConfig(key = TAGS, value = "a:sys")
  @WithConfig(key = API_KEY, value = "sys-api-key")
  @WithConfig(key = "DD_TAGS", value = "b:env", env = true)
  @WithConfig(key = "DD_AGENT_PORT", value = "1111", env = true)
  @WithConfig(key = "DD_API_KEY", value = "env-api-key", env = true)
  void resolvesValuesOfPropertiesOverride(
      boolean file, String type, String key, List<String> aliases, String expected)
      throws IOException {
    Properties provided = new Properties();
    provided.setProperty("api-key", "provided-api-key");
    provided.setProperty("agent.port", "3333");
    provided.setProperty("tags", "b:provided");
    provided.put("version", 1);
    if (file) {
      provided.setProperty(
          "trace.config",
          propertiesFile(this.tempDir.resolve("dd.properties"), "dd.tags=c:file").toString());
    }
    Inputs inputs = noStableConfigInputs();

    Object legacyValue = legacyValue(inputs.legacyOverrideProvider(provided), type, key, aliases);
    Object componentValue =
        inputs.overrideResolver(provided, ConfigReporter.NO_OP).resolve(spec(type, key, aliases));

    assertEquals(legacyValue, componentValue);
    assertEquals(expected, render(componentValue));
  }

  /**
   * Checks that the legacy provider and the config component resolve {@code DD_ENV} to the same
   * value, from the same origin.
   *
   * @param provider the legacy provider
   * @param resolver the factory of the config component resolver, from its reporter
   * @param value the expected value
   * @param origin the expected origin of the value
   * @param configId the expected stable configuration id of the value
   */
  private static void assertEnvResolution(
      ConfigProvider provider,
      Function<ConfigReporter, ConfigResolver> resolver,
      String value,
      ConfigOrigin origin,
      String configId) {
    ConfigCollector.get().collect();
    String legacyValue = provider.getString("env");
    List<ConfigSetting> legacyReports = new ArrayList<>();
    for (Map<String, ConfigSetting> settings : ConfigCollector.get().collect().values()) {
      legacyReports.addAll(settings.values());
    }
    List<ConfigSetting> componentReports = new ArrayList<>();
    String componentValue =
        resolver
            .apply((name, reported, reportedOrigin, seqId, reportedConfigId, sensitive) ->
                componentReports.add(
                    ConfigSetting.of(name, reported, reportedOrigin, seqId, reportedConfigId)))
            .resolve(KeySpec.builder("DD_ENV", STRING).build());
    ConfigSetting legacyUsed = used(legacyReports);
    ConfigSetting componentUsed = used(componentReports);

    assertEquals(value, legacyValue);
    assertEquals(value, componentValue);
    assertEquals(origin, legacyUsed.origin);
    assertEquals(origin, componentUsed.origin);
    assertEquals(configId, legacyUsed.configId);
    assertEquals(configId, componentUsed.configId);
  }

  @TableTest({
    "scenario                                  | type    | key                     | aliases        | expected                 ",
    "highest of several sources                | string  | env                     | []             | sys-env                  ",
    "fleet stable config over environment      | string  | version                 | []             | fleet-version            ",
    "boolean from local stable config          | boolean | logs.injection          | []             | false                    ",
    "alias in environment over properties file | int     | trace.agent.port        | [agent.port]   | 1111                     ",
    "list from CI environment                  | list    | trace.propagation.style | []             | '[datadog, tracecontext]'",
    "double mapped from OpenTelemetry          | double  | trace.sample.rate       | []             | 0.5                      ",
    "alias from captured environment           | string  | service                 | [service.name] | captured-service         ",
    "map merged across sources                 | map     | tags                    | []             | '{a=sys, b=env, c=local}'",
    "API key from environment                  | apiKey  | api-key                 | []             | env-api-key              ",
    "application key alias from environment    | apiKey  | application-key         | [app-key]      | env-app-key              ",
    "unset key                                 | string  | trace.agent.url         | []             |                          "
  })
  @WithConfig(key = ENV, value = "sys-env")
  @WithConfig(key = TAGS, value = "a:sys")
  @WithConfig(key = API_KEY, value = "sys-api-key")
  @WithConfig(key = APPLICATION_KEY, value = "sys-application-key")
  @WithConfig(key = TRACE_OTEL_ENABLED, value = "true")
  @WithConfig(key = "DD_ENV", value = "env-env", env = true)
  @WithConfig(key = "DD_VERSION", value = "env-version", env = true)
  @WithConfig(key = "DD_TAGS", value = "a:env,b:env", env = true)
  @WithConfig(key = "DD_AGENT_PORT", value = "1111", env = true)
  @WithConfig(key = "DD_API_KEY", value = "env-api-key", env = true)
  @WithConfig(key = "DD_APP_KEY", value = "env-app-key", env = true)
  @WithConfig(
      key = "OTEL_TRACES_SAMPLER",
      value = "parentbased_traceidratio",
      env = true,
      addPrefix = false)
  @WithConfig(key = "OTEL_TRACES_SAMPLER_ARG", value = "0.5", env = true, addPrefix = false)
  void resolvesValuesOfConfigProvider(
      String type, String key, List<String> aliases, String expected) throws IOException {
    injectSysConfig(
        "trace.config",
        propertiesFile(
                this.tempDir.resolve("dd.properties"),
                "dd.env=file-env",
                "dd.trace.agent.port=2222")
            .toString());
    CapturedEnvironment.get().getProperties().put("service.name", "captured-service");
    Map<String, String> fleet = new HashMap<>();
    fleet.put("DD_ENV", "fleet-env");
    fleet.put("DD_VERSION", "fleet-version");
    Map<String, String> local = new HashMap<>();
    local.put("DD_LOGS_INJECTION", "false");
    local.put("DD_TAGS", "c:local");
    Inputs inputs =
        new Inputs(
            stableConfig(this.tempDir, FLEET_STABLE_CONFIG, "fleet-id", fleet),
            stableConfig(this.tempDir, LOCAL_STABLE_CONFIG, "local-id", local),
            singletonMap("DD_TRACE_PROPAGATION_STYLE", "datadog,tracecontext"));

    Object legacyValue = legacyValue(inputs.legacyProvider(), type, key, aliases);
    Object componentValue = inputs.resolver(ConfigReporter.NO_OP).resolve(spec(type, key, aliases));

    assertEquals(legacyValue, componentValue);
    assertEquals(expected, render(componentValue));
  }

  @Test
  @WithConfig(key = API_KEY, value = "sys-api-key")
  @WithConfig(key = APP_KEY, value = "sys-app-key")
  void refusesApiKeysFromSystemPropertiesUnlikeLegacyPlainReads() {
    Inputs inputs = noStableConfigInputs();
    ConfigProvider provider = inputs.legacyProvider();
    ConfigResolver resolver = inputs.resolver(ConfigReporter.NO_OP);

    assertEquals("sys-api-key", provider.getString("api-key"));
    assertEquals("sys-app-key", provider.getString("application-key", null, "app-key"));
    assertNull(
        provider.getStringExcludingSource("api-key", null, SystemPropertiesConfigSource.class));
    assertNull(resolver.resolve(spec("string", "api-key", emptyList())));
    assertNull(resolver.resolve(spec("string", "application-key", singletonList("app-key"))));
  }

  @TableTest({
    "scenario          | property           | key            ",
    "environment form  | DD_SITE            | site           ",
    "dashes for dots   | dd.trace-agent-url | trace.agent.url",
    "upper case prefix | DD.VERSION         | version        "
  })
  void acceptsWiderSystemPropertySpellings(String property, String key) {
    injectSysConfig(property, "value", false);
    Inputs inputs = noStableConfigInputs();

    assertNull(inputs.legacyProvider().getString(key));
    assertEquals(
        "value", inputs.resolver(ConfigReporter.NO_OP).resolve(spec("string", key, emptyList())));
  }

  private Inputs noStableConfigInputs() {
    return new Inputs(
        missingStableConfig(this.tempDir, FLEET_STABLE_CONFIG),
        missingStableConfig(this.tempDir, LOCAL_STABLE_CONFIG),
        null);
  }

  @Nullable
  private static Object legacyValue(
      ConfigProvider provider, String type, String key, List<String> aliases) {
    String[] legacyAliases = aliases.toArray(new String[0]);
    switch (type) {
      case "string":
        return provider.getString(key, null, legacyAliases);
      case "apiKey":
        return provider.getStringExcludingSource(
            key, null, SystemPropertiesConfigSource.class, legacyAliases);
      case "boolean":
        return provider.getBoolean(key, legacyAliases);
      case "int":
        return provider.getInteger(key, legacyAliases);
      case "double":
        assertEquals(0, legacyAliases.length, "ConfigProvider reads doubles without aliases");
        return provider.getDouble(key);
      case "list":
        return provider.getList(key, null, legacyAliases);
      case "map":
        return provider.getMergedMap(key, legacyAliases);
      default:
        throw new IllegalArgumentException("Unknown type " + type);
    }
  }

  private static KeySpec<?> spec(String type, String key, List<String> aliases) {
    String name = propertyNameToEnvironmentVariableName(key);
    String[] names = new String[aliases.size()];
    for (int i = 0; i < names.length; i++) {
      names[i] = propertyNameToEnvironmentVariableName(aliases.get(i));
    }
    switch (type) {
      case "string":
      case "apiKey":
        return KeySpec.builder(name, STRING).aliases(names).build();
      case "boolean":
        return KeySpec.builder(name, BOOLEAN).aliases(names).build();
      case "int":
        return KeySpec.builder(name, INTEGER).aliases(names).build();
      case "double":
        return KeySpec.builder(name, DOUBLE).aliases(names).build();
      case "list":
        return KeySpec.builder(name, LIST).aliases(names).build();
      case "map":
        return KeySpec.builder(name, map(KEY_VALUE)).aliases(names).resolution(MERGE).build();
      default:
        throw new IllegalArgumentException("Unknown type " + type);
    }
  }

  @Nullable
  private static String render(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    return String.valueOf(value instanceof Map ? new TreeMap<>((Map<?, ?>) value) : value);
  }

  /**
   * Returns the report of {@code DD_ENV} with the highest sequence id, which holds the value in
   * use.
   *
   * @param reports the reported settings
   * @return the setting of the value in use
   */
  private static ConfigSetting used(List<ConfigSetting> reports) {
    ConfigSetting used = null;
    for (ConfigSetting setting : reports) {
      if ("DD_ENV".equals(setting.key) && (used == null || setting.seqId > used.seqId)) {
        used = setting;
      }
    }
    if (used == null) {
      throw new AssertionError("DD_ENV not reported");
    }
    return used;
  }

  /** The inputs that are not read from the process: stable configuration and CI environment. */
  private static final class Inputs {
    private final StableConfigSource fleet;
    private final StableConfigSource local;
    @Nullable private final Map<String, String> ciEnvironmentVariables;

    Inputs(
        StableConfigSource fleet,
        StableConfigSource local,
        @Nullable Map<String, String> ciEnvironmentVariables) {
      this.fleet = fleet;
      this.local = local;
      this.ciEnvironmentVariables = ciEnvironmentVariables;
    }

    ConfigProvider legacyProvider() {
      return ConfigProvider.createDefault(this.fleet, this.local, this.ciEnvironmentVariables);
    }

    ConfigResolver resolver(ConfigReporter reporter) {
      return new ConfigResolver(
          DefaultConfigSources.create(
              ConfigDiagnostics.NO_OP, this.fleet, this.local, this.ciEnvironmentVariables),
          reporter,
          ConfigDiagnostics.NO_OP);
    }

    ConfigProvider legacyOverrideProvider(Properties properties) {
      return ConfigProvider.withPropertiesOverride(properties, this.fleet, this.local);
    }

    ConfigResolver overrideResolver(Properties properties, ConfigReporter reporter) {
      return new ConfigResolver(
          DefaultConfigSources.withPropertiesOverride(
              properties, ConfigDiagnostics.NO_OP, this.fleet, this.local),
          reporter,
          ConfigDiagnostics.NO_OP);
    }
  }
}
