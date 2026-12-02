package datadog.trace.bootstrap.config.provider;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.FLEET_STABLE_CONFIG;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.ConfigOrigin.LOCAL_STABLE_CONFIG;
import static datadog.trace.api.config.GeneralConfig.API_KEY;
import static datadog.trace.api.config.GeneralConfig.APPLICATION_KEY;
import static datadog.trace.bootstrap.config.provider.ConfigTestFiles.missingStableConfig;
import static datadog.trace.bootstrap.config.provider.ConfigTestFiles.propertiesFile;
import static datadog.trace.bootstrap.config.provider.ConfigTestFiles.stableConfig;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectEnvConfig;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import datadog.config.source.ConfigSource;
import datadog.config.source.EnvironmentConfigSource;
import datadog.config.source.MapConfigSource;
import datadog.config.source.PropertiesConfigSource;
import datadog.config.source.SystemPropertiesConfigSource;
import datadog.environment.SystemProperties;
import datadog.trace.api.env.CapturedEnvironment;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

@ExtendWith({WithConfigExtension.class, CapturedEnvironmentExtension.class})
class DefaultConfigSourcesTest {
  @TempDir Path tempDir;

  @Test
  void createsSourcesInLegacyOrder() throws IOException {
    injectSysConfig(
        "trace.config", propertiesFile(this.tempDir.resolve("dd.properties")).toString());

    List<ConfigSource> sources = create(singletonMap("DD_ENV", "ci"));

    assertEquals(
        asList(JVM_PROP, FLEET_STABLE_CONFIG, ENV, ENV, JVM_PROP, ENV, LOCAL_STABLE_CONFIG, ENV),
        origins(sources));
    assertInstanceOf(SystemPropertiesConfigSource.class, sources.get(0));
    assertInstanceOf(MapConfigSource.class, sources.get(2));
    assertInstanceOf(EnvironmentConfigSource.class, sources.get(3));
    assertInstanceOf(PropertiesConfigSource.class, sources.get(4));
    assertThrows(UnsupportedOperationException.class, () -> sources.remove(0));
  }

  @Test
  void createsDefaultSourcesWithoutCiEnvironmentNorPropertiesFile() {
    List<ConfigSource> sources = DefaultConfigSources.create();

    assertEquals(
        asList(JVM_PROP, FLEET_STABLE_CONFIG, ENV, ENV, LOCAL_STABLE_CONFIG, ENV),
        origins(sources));
  }

  @Test
  @WithConfig(key = "dd.service", value = "sys-service")
  @WithConfig(key = API_KEY, value = "sys-api-key")
  @WithConfig(key = APPLICATION_KEY, value = "sys-application-key")
  @WithConfig(key = "dd.app.key", value = "sys-app-key")
  void refusesApiKeysFromSystemProperties() {
    ConfigSource systemProperties = ofType(create(null), SystemPropertiesConfigSource.class);

    assertEquals("sys-service", systemProperties.get("DD_SERVICE"));
    assertNull(systemProperties.get("DD_API_KEY"));
    assertNull(systemProperties.get("DD_APPLICATION_KEY"));
    assertNull(systemProperties.get("DD_APP_KEY"));
  }

  @Test
  @WithConfig(key = "dd.service", value = "before")
  @WithConfig(key = "DD_ENV", value = "before", env = true)
  void snapshotsSystemPropertiesAndEnvironment() {
    List<ConfigSource> sources = create(null);
    injectSysConfig("service", "after");
    injectEnvConfig("DD_ENV", "after");

    assertEquals("before", ofType(sources, SystemPropertiesConfigSource.class).get("DD_SERVICE"));
    assertEquals("before", ofType(sources, EnvironmentConfigSource.class).get("DD_ENV"));
  }

  @TableTest({
    "scenario            | origin              | configId | name       | expected",
    "fleet value         | FLEET_STABLE_CONFIG | fleet-id | DD_SERVICE | stable  ",
    "local value         | LOCAL_STABLE_CONFIG | local-id | DD_SERVICE | stable  ",
    "property form unset | FLEET_STABLE_CONFIG | fleet-id | service    |         ",
    "absent key          | LOCAL_STABLE_CONFIG |          | DD_ENV     |         "
  })
  void readsStableConfigByDeclarationName(
      ConfigOrigin origin, String configId, String name, String expected) throws IOException {
    StableConfigSource stableConfig =
        stableConfig(this.tempDir, origin, configId, singletonMap("DD_SERVICE", "stable"));
    List<ConfigSource> sources =
        origin == FLEET_STABLE_CONFIG
            ? create(stableConfig, missingStableConfig(this.tempDir, LOCAL_STABLE_CONFIG), null)
            : create(missingStableConfig(this.tempDir, FLEET_STABLE_CONFIG), stableConfig, null);
    ConfigSource source = ofOrigin(sources, origin);

    assertEquals(expected, source.get(name));
    assertEquals(origin, source.origin());
    assertEquals(configId, source.configId());
  }

  @Test
  void readsNothingFromMissingStableConfig() {
    List<ConfigSource> sources = create(null);

    for (ConfigSource source :
        asList(ofOrigin(sources, FLEET_STABLE_CONFIG), ofOrigin(sources, LOCAL_STABLE_CONFIG))) {
      assertNull(source.get("DD_SERVICE"));
      assertNull(source.configId());
    }
  }

  @Test
  void readsCiEnvironmentByEnvironmentVariableName() {
    ConfigSource ciEnvironment =
        ofType(create(singletonMap("DD_SERVICE", "ci-service")), MapConfigSource.class);

    assertEquals("ci-service", ciEnvironment.get("DD_SERVICE"));
    assertNull(ciEnvironment.get("DD_ENV"));
    assertEquals(ENV, ciEnvironment.origin());
    assertNull(ciEnvironment.configId());
  }

  @TableTest({
    "scenario                        | systemProperty | environmentVariable | service",
    "system property                 | a.properties   |                     | a      ",
    "environment variable            |                | b.properties        | b      ",
    "system property before variable | a.properties   | b.properties        | a      ",
    "home directory                  | ~/a.properties |                     | a      "
  })
  void readsPropertiesFileInPrefixedMode(
      String systemProperty, String environmentVariable, String service) throws IOException {
    propertiesFile(this.tempDir.resolve("a.properties"), "dd.service=a", "version=ignored");
    propertiesFile(this.tempDir.resolve("b.properties"), "dd.service=b", "version=ignored");
    injectSysConfig("user.home", this.tempDir.toString(), false);
    if (systemProperty != null) {
      injectSysConfig("trace.config", path(systemProperty));
    }
    if (environmentVariable != null) {
      injectEnvConfig("DD_TRACE_CONFIG", path(environmentVariable));
    }

    ConfigSource propertiesFile = ofType(create(null), PropertiesConfigSource.class);

    assertEquals(service, propertiesFile.get("DD_SERVICE"));
    assertNull(propertiesFile.get("DD_VERSION"));
    assertEquals(JVM_PROP, propertiesFile.origin());
  }

  @TableTest({
    "scenario      | path              ",
    "no file named |                   ",
    "missing file  | missing.properties",
    "empty name    | ''                "
  })
  void skipsAbsentPropertiesFile(String path) {
    if (path != null) {
      // set without rebuilding the legacy Config, which fails on an empty name
      SystemProperties.set("dd.trace.config", path.isEmpty() ? path : path(path));
    }

    List<ConfigSource> sources = create(null);

    assertEquals(6, sources.size());
    for (ConfigSource source : sources) {
      assertFalse(source instanceof PropertiesConfigSource);
    }
  }

  @TableTest({
    "scenario                    | traceOtelEnabled | sdkDisabled | name                                | expected    ",
    "mapped setting              | true             |             | DD_SERVICE_NAME                     | otel-service",
    "mapped OpenTelemetry key    | true             |             | DD_OTEL_TRACES_SPAN_METRICS_ENABLED | true        ",
    "OpenTelemetry name unmapped | true             |             | OTEL_SERVICE_NAME                   |             ",
    "OpenTelemetry not enabled   | false            |             | DD_SERVICE_NAME                     |             ",
    "OpenTelemetry SDK disabled  | true             | true        | DD_TRACE_ENABLED                    | false       "
  })
  void readsOpenTelemetryMappingByDeclarationName(
      String traceOtelEnabled, String sdkDisabled, String name, String expected) {
    injectSysConfig("trace.otel.enabled", traceOtelEnabled);
    if (sdkDisabled != null) {
      injectEnvConfig("OTEL_SDK_DISABLED", sdkDisabled, false);
    }
    injectEnvConfig("OTEL_SERVICE_NAME", "otel-service", false);
    injectEnvConfig("OTEL_TRACES_SPAN_METRICS_ENABLED", "true", false);
    List<ConfigSource> sources = create(null);
    ConfigSource otelEnvironment = openTelemetry(sources);

    assertEquals(expected, otelEnvironment.get(name));
    assertEquals(ENV, otelEnvironment.origin());
    assertNull(otelEnvironment.configId());
  }

  @Test
  void snapshotsCapturedEnvironmentByDeclarationName() {
    Map<String, String> properties = CapturedEnvironment.get().getProperties();
    properties.put("service.name", "captured-service");
    List<ConfigSource> sources = create(null);
    properties.put("service.name", "changed-service");
    ConfigSource capturedEnvironment = capturedEnvironment(sources);

    assertEquals("captured-service", capturedEnvironment.get("DD_SERVICE_NAME"));
    assertNull(capturedEnvironment.get("service.name"));
    assertEquals(ENV, capturedEnvironment.origin());
    assertNull(capturedEnvironment.configId());
  }

  @Test
  @WithConfig(key = "dd.env", value = "lower")
  @WithConfig(key = "DD_ENV", value = "upper", addPrefix = false)
  void reportsAmbiguousSpellingsToDiagnostics() throws IOException {
    injectSysConfig(
        "trace.config",
        propertiesFile(
                this.tempDir.resolve("dd.properties"), "dd.version=lower", "DD_VERSION=upper")
            .toString());
    List<String> ambiguities = new ArrayList<>();
    ConfigDiagnostics diagnostics =
        new ConfigDiagnostics() {
          @Override
          public void ambiguousSpelling(
              String name, ConfigOrigin origin, String usedProperty, String ignoredProperty) {
            ambiguities.add(name + " " + origin + " " + usedProperty + " " + ignoredProperty);
          }
        };

    DefaultConfigSources.create(
        diagnostics,
        missingStableConfig(this.tempDir, FLEET_STABLE_CONFIG),
        missingStableConfig(this.tempDir, LOCAL_STABLE_CONFIG),
        null);

    assertEquals(
        asList("DD_ENV JVM_PROP DD_ENV dd.env", "DD_VERSION JVM_PROP DD_VERSION dd.version"),
        ambiguities);
  }

  private String path(String name) {
    return name.startsWith("~") ? name : this.tempDir.resolve(name).toString();
  }

  private List<ConfigSource> create(Map<String, String> ciEnvironmentVariables) {
    return create(
        missingStableConfig(this.tempDir, FLEET_STABLE_CONFIG),
        missingStableConfig(this.tempDir, LOCAL_STABLE_CONFIG),
        ciEnvironmentVariables);
  }

  private static List<ConfigSource> create(
      StableConfigSource fleet,
      StableConfigSource local,
      Map<String, String> ciEnvironmentVariables) {
    return DefaultConfigSources.create(
        ConfigDiagnostics.NO_OP, fleet, local, ciEnvironmentVariables);
  }

  /**
   * Returns the first source of a type in a chain, such as the CI environment, the first map source
   * when there is one.
   *
   * @param sources the chain
   * @param type the type of the source
   * @return the source
   */
  private static ConfigSource ofType(
      List<ConfigSource> sources, Class<? extends ConfigSource> type) {
    for (ConfigSource source : sources) {
      if (type.isInstance(source)) {
        return source;
      }
    }
    throw new AssertionError("No " + type.getSimpleName() + " in " + sources);
  }

  /**
   * Returns the first source of an origin in a chain, such as a stable configuration.
   *
   * @param sources the chain
   * @param origin the origin of the source
   * @return the source
   */
  private static ConfigSource ofOrigin(List<ConfigSource> sources, ConfigOrigin origin) {
    for (ConfigSource source : sources) {
      if (source.origin() == origin) {
        return source;
      }
    }
    throw new AssertionError("No " + origin + " source in " + sources);
  }

  /**
   * Returns the settings mapped from OpenTelemetry: the third source from the end of a chain.
   *
   * @param sources the chain
   * @return the source
   */
  private static ConfigSource openTelemetry(List<ConfigSource> sources) {
    return sources.get(sources.size() - 3);
  }

  /**
   * Returns the captured environment: the last source of a chain.
   *
   * @param sources the chain
   * @return the source
   */
  private static ConfigSource capturedEnvironment(List<ConfigSource> sources) {
    return sources.get(sources.size() - 1);
  }

  private static List<ConfigOrigin> origins(List<ConfigSource> sources) {
    List<ConfigOrigin> origins = new ArrayList<>();
    for (ConfigSource source : sources) {
      origins.add(source.origin());
    }
    return origins;
  }
}
