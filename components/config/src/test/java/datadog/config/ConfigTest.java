package datadog.config;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.FLEET_STABLE_CONFIG;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.internal.ConfigInternals.freeze;
import static datadog.config.internal.ConfigInternals.isBuildTime;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.internal.TestSources.source;
import static datadog.config.internal.TestSources.stableSource;
import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.internal.Conversion;
import datadog.config.internal.KeySpec;
import datadog.config.source.ConfigSource;
import datadog.config.test.RecordingConfigReporter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ConfigTest {
  private static final String SITE = "DD_SITE";
  private static final String KAFKA = "DD_TRACE_KAFKA_ENABLED";
  private static final KeySpec<String> SITE_SPEC =
      KeySpec.builder(SITE, Conversion.STRING)
          .defaultValue("datadoghq.com")
          .binding("AIGuardConfig.site()")
          .build();
  private static final KeySpec<Boolean> KAFKA_SPEC = buildTimeToggle(KAFKA);

  private final RecordingConfigReporter reporter = new RecordingConfigReporter();
  private final RecordingDiagnostics diagnostics = new RecordingDiagnostics();

  @Test
  void isRuntimeWithoutSourcesByDefault() {
    Config config = Config.builder().build();

    assertFalse(isBuildTime(config));
    assertEquals("datadoghq.com", resolve(config, SITE_SPEC));
  }

  @Test
  void resolvesFromHighestPrecedenceSource() {
    Config config =
        Config.builder().sources(source(JVM_PROP, SITE, "prop"), source(ENV, SITE, "env")).build();

    assertEquals("prop", resolve(config, SITE_SPEC));
  }

  @Test
  void replacesSources() {
    Config config =
        Config.builder()
            .sources(source(JVM_PROP, SITE, "prop"))
            .sources(singletonList(source(ENV, SITE, "env")))
            .build();

    assertEquals("env", resolve(config, SITE_SPEC));
  }

  @Test
  void resolvesAndReportsEachKeyOnce() {
    Config config = runtime(source(ENV, SITE, "datad0g.com", "DD_TRACE_AGENT_PORT", "x"));
    KeySpec<String> otherBinding =
        KeySpec.builder(SITE, Conversion.STRING)
            .defaultValue("datadoghq.com")
            .binding("IntakeConfig.site()")
            .build();
    KeySpec<Integer> port =
        KeySpec.builder("DD_TRACE_AGENT_PORT", Conversion.INTEGER).defaultValue(8126).build();

    assertEquals("datad0g.com", resolve(config, SITE_SPEC));
    assertEquals("datad0g.com", resolve(config, otherBinding));
    assertEquals(8126, resolve(config, port));
    assertEquals(8126, resolve(config, port));

    assertEquals(
        asList(
            "DD_SITE 1 DEFAULT datadoghq.com",
            "DD_SITE 2 ENV datad0g.com",
            "DD_SITE 3 ENV datad0g.com",
            "DD_TRACE_AGENT_PORT 1 DEFAULT 8126",
            "DD_TRACE_AGENT_PORT 2 ENV x",
            "DD_TRACE_AGENT_PORT 3 DEFAULT 8126"),
        this.reporter.reports());
    assertEquals(
        singletonList("invalid DD_TRACE_AGENT_PORT x ENV NumberFormatException"),
        this.diagnostics.events);
  }

  @Test
  void buildTimeConfigReadsBuildTimeKeys() {
    Config config = Config.builder().sources(source(ENV, KAFKA, "false")).buildTime().build();

    assertTrue(isBuildTime(config));
    assertFalse(resolve(config, KAFKA_SPEC));
  }

  @Test
  void buildTimeConfigRefusesRuntimeKeys() {
    Config config = Config.builder().sources(source(ENV, SITE, "datad0g.com")).buildTime().build();

    assertRuntimeKeyAtBuildTime("AIGuardConfig.site()", SITE, () -> resolve(config, SITE_SPEC));
  }

  @TableTest({
    "scenario      | firstBinding                         | secondBinding                  | message                                                                                                                                                                                      ",
    "with bindings | InstrumentationConfig.kafkaEnabled() | MessagingConfig.kafkaEnabled() | DD_TRACE_KAFKA_ENABLED is bound as BUILD_TIME by InstrumentationConfig.kafkaEnabled() and as RUNTIME by MessagingConfig.kafkaEnabled(). Declare the same lifecycle on every binding of a key.",
    "no binding    |                                      |                                | DD_TRACE_KAFKA_ENABLED is bound as BUILD_TIME and as RUNTIME. Declare the same lifecycle on every binding of a key.                                                                          "
  })
  void refusesBindingsOfAnotherLifecycle(
      @Nullable String firstBinding, @Nullable String secondBinding, String message) {
    Config config = runtime();
    KeySpec<Boolean> buildTime =
        KeySpec.builder(KAFKA, Conversion.BOOLEAN)
            .defaultValue(true)
            .lifecycle(BUILD_TIME)
            .binding(firstBinding)
            .build();
    KeySpec<Boolean> runtime =
        KeySpec.builder(KAFKA, Conversion.BOOLEAN).binding(secondBinding).build();
    resolve(config, buildTime);

    ConfigLifecycleException exception =
        assertThrows(ConfigLifecycleException.class, () -> resolve(config, runtime));
    assertEquals(message, exception.getMessage());
    assertTrue(resolve(config, buildTime));
  }

  @Test
  void refusesToLoadGroupsFromKeysThatAreNotDescriptors() {
    ConfigGroupKey<Object> key =
        new ConfigGroupKey<Object>() {
          @Override
          public String toString() {
            return "ExampleConfig";
          }
        };

    IllegalArgumentException exception =
        assertThrows(IllegalArgumentException.class, () -> runtime().load(key));
    assertEquals(
        "ExampleConfig is not a config group key: use the key that the group declares",
        exception.getMessage());
  }

  @Test
  void buildTimeConfigCannotHaveFrozenValues() {
    FrozenConfig frozen = freeze(Config.builder().buildTime().build());
    Config.Builder builder = Config.builder().buildTime().frozenBuildTimeValues(frozen);

    IllegalStateException exception = assertThrows(IllegalStateException.class, builder::build);
    assertEquals(
        "A build-time Config cannot have frozen build-time values", exception.getMessage());
  }

  @Test
  void onlyBuildTimeConfigFreezes() {
    Config config = runtime();

    IllegalStateException exception =
        assertThrows(IllegalStateException.class, () -> freeze(config));
    assertEquals("Only a build-time Config can be frozen", exception.getMessage());
  }

  @Test
  void imageRuntimeReadsFrozenBuildTimeKeysWithTheirBuildOrigins() {
    Config build =
        buildTime(
            source(JVM_PROP, KAFKA, "false"),
            stableSource(FLEET_STABLE_CONFIG, "fleet-1", KAFKA, "true"));
    resolve(build, KAFKA_SPEC);
    FrozenConfig frozen = freeze(build);

    Config image = image(frozen, source(ENV, KAFKA, "false", SITE, "datad0g.com"));

    assertFalse(resolve(image, KAFKA_SPEC));
    assertFalse(resolve(image, KAFKA_SPEC));
    assertEquals("datad0g.com", resolve(image, SITE_SPEC));
    assertEquals(
        asList(
            "DD_TRACE_KAFKA_ENABLED 1 DEFAULT true",
            "DD_TRACE_KAFKA_ENABLED 2 FLEET_STABLE_CONFIG true fleet-1",
            "DD_TRACE_KAFKA_ENABLED 3 JVM_PROP false",
            "DD_TRACE_KAFKA_ENABLED 4 JVM_PROP false",
            "DD_SITE 1 DEFAULT datadoghq.com",
            "DD_SITE 2 ENV datad0g.com",
            "DD_SITE 3 ENV datad0g.com"),
        this.reporter.reports());
    assertEquals(emptyList(), this.diagnostics.events);
  }

  @TableTest({
    "scenario           | built | live  | value | events                                     ",
    "live overrides     | false | true  | false | [ignored DD_TRACE_KAFKA_ENABLED false true]",
    "live same value    | true  | 1     | true  | []                                         ",
    "live unset         | false |       | false | []                                         ",
    "built unset        |       | false | true  | [ignored DD_TRACE_KAFKA_ENABLED true false]",
    "live invalid value | false | yes   | false | []                                         "
  })
  void reportsLiveValuesThatFrozenKeysIgnore(
      @Nullable String built, @Nullable String live, boolean value, List<String> events) {
    Config build = buildTime(source(JVM_PROP, KAFKA, built));
    resolve(build, KAFKA_SPEC);
    Config image = image(freeze(build), source(ENV, KAFKA, live));

    assertEquals(value, resolve(image, KAFKA_SPEC));
    assertEquals(value, resolve(image, KAFKA_SPEC));
    assertEquals(events, this.diagnostics.events);
  }

  @Test
  void redactsLiveValuesThatSensitiveFrozenKeysIgnore() {
    KeySpec<String> secret =
        KeySpec.builder("DD_SECRET", Conversion.STRING)
            .sensitive(true)
            .lifecycle(BUILD_TIME)
            .build();
    Config build = buildTime(source(JVM_PROP, "DD_SECRET", "built"));
    resolve(build, secret);
    Config image = image(freeze(build), source(ENV, "DD_SECRET", "live"));

    assertEquals("built", resolve(image, secret));
    assertEquals(singletonList("ignored DD_SECRET built live sensitive"), this.diagnostics.events);
  }

  @Test
  void freezesTheBuildTimeKeysResolvedBeforeAndAfterTheFreeze() {
    String legacy = "DD_LEGACY_CONTEXT_MANAGER_ENABLED";
    KeySpec<Boolean> legacySpec = buildTimeToggle(legacy);
    Map<String, String> values = new HashMap<>();
    values.put(KAFKA, "false");
    values.put(legacy, "false");
    Config build = buildTime(new MutableSource(values));
    resolve(build, KAFKA_SPEC);
    FrozenConfig frozen = freeze(build);
    values.put(KAFKA, "true");
    resolve(build, legacySpec);
    values.put(legacy, "true");

    Config image = image(frozen, source(ENV, legacy, "true"));

    assertFalse(resolve(image, KAFKA_SPEC));
    assertFalse(resolve(image, legacySpec));
    assertEquals(
        singletonList("ignored DD_LEGACY_CONTEXT_MANAGER_ENABLED false true"),
        this.diagnostics.events);
  }

  @Test
  void readsBuildTimeKeysTheImageBuildDidNotResolveFromLiveSources() {
    Config build = buildTime(source(JVM_PROP, KAFKA, "false"));
    FrozenConfig frozen = freeze(build);

    Config image = image(frozen, source(ENV, KAFKA, "true"));

    assertTrue(resolve(image, KAFKA_SPEC));
    assertEquals(emptyList(), this.diagnostics.events);
  }

  private Config runtime(ConfigSource... sources) {
    return Config.builder()
        .sources(sources)
        .reporter(this.reporter)
        .diagnostics(this.diagnostics)
        .build();
  }

  private static Config buildTime(ConfigSource... sources) {
    return Config.builder().sources(sources).buildTime().build();
  }

  private Config image(FrozenConfig frozen, ConfigSource... sources) {
    return Config.builder()
        .sources(sources)
        .reporter(this.reporter)
        .diagnostics(this.diagnostics)
        .frozenBuildTimeValues(frozen)
        .build();
  }

  private static KeySpec<Boolean> buildTimeToggle(String name) {
    return KeySpec.builder(name, Conversion.BOOLEAN)
        .defaultValue(true)
        .lifecycle(BUILD_TIME)
        .binding("InstrumentationConfig.toggle()")
        .build();
  }

  /** A source over a map that tests change, unlike the snapshot sources. */
  private static final class MutableSource implements ConfigSource {
    private final Map<String, String> values;

    MutableSource(Map<String, String> values) {
      this.values = values;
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
}
