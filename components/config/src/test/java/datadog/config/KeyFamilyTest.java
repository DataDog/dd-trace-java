package datadog.config;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.internal.ConfigInternals.family;
import static datadog.config.internal.ConfigInternals.freeze;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.internal.TestSources.source;
import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.internal.Conversion;
import datadog.config.internal.FamilySpec;
import datadog.config.internal.KeySpec;
import datadog.config.source.ConfigSource;
import datadog.config.test.RecordingConfigReporter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class KeyFamilyTest {
  private static final String PATTERN = "DD_TRACE_{name}_ENABLED";
  private static final String BINDING = "InstrumentationConfig.integrationToggles()";
  private static final FamilySpec<Boolean> TOGGLES = toggles(BUILD_TIME);

  private final RecordingConfigReporter reporter = new RecordingConfigReporter();
  private final RecordingDiagnostics diagnostics = new RecordingDiagnostics();

  @TableTest({
    "scenario           | name      | key                       ",
    "lower case         | kafka     | DD_TRACE_KAFKA_ENABLED    ",
    "dotted             | akka.http | DD_TRACE_AKKA_HTTP_ENABLED",
    "dashed, mixed case | Akka-Http | DD_TRACE_AKKA_HTTP_ENABLED",
    "environment form   | AKKA_HTTP | DD_TRACE_AKKA_HTTP_ENABLED"
  })
  void normalizesNames(String name, String key) {
    KeyFamily<Boolean> toggles = toggles(source(ENV, key, "false"));

    assertFalse(toggles.get(name, true));
  }

  @TableTest({
    "scenario     | name                              ",
    "key          | DD_TRACE_KAFKA_ENABLED            ",
    "first alias  | DD_TRACE_INTEGRATION_KAFKA_ENABLED",
    "second alias | DD_INTEGRATION_KAFKA_ENABLED      "
  })
  void resolvesDeclaredAliases(String name) {
    assertFalse(toggles(source(ENV, name, "false")).get("kafka", true));
  }

  @Test
  void readsFallbackOfEachCallWhenUnset() {
    KeyFamily<Boolean> toggles = toggles(source(ENV, "DD_TRACE_GRPC_ENABLED", "true"));

    assertFalse(toggles.get("kafka", false));
    assertTrue(toggles.get("kafka", true));
    assertTrue(toggles.get("grpc", false));
    assertEquals(
        asList(
            "DD_TRACE_KAFKA_ENABLED 1 DEFAULT false",
            "DD_TRACE_GRPC_ENABLED 1 DEFAULT false",
            "DD_TRACE_GRPC_ENABLED 2 ENV true",
            "DD_TRACE_GRPC_ENABLED 3 ENV true"),
        this.reporter.reports());
  }

  @TableTest({
    "scenario                      | high | low | fallback | value",
    "invalid number skipped        | x    | 42  | 7        | 42   ",
    "invalid numbers read fallback | x    | y   | 7        | 7    ",
    "valid number over invalid     | 1    | x   | 7        | 1    ",
    "valid number                  | 1    | 42  | 7        | 1    "
  })
  void skipsInvalidValuesThenReadsFallback(String high, String low, int fallback, int value) {
    FamilySpec<Integer> spec =
        FamilySpec.builder("DD_{name}_TIMEOUT", Conversion.INTEGER)
            .member("DD_AGENT_TIMEOUT")
            .build();
    Config config =
        Config.builder()
            .sources(
                source(JVM_PROP, "DD_AGENT_TIMEOUT", high), source(ENV, "DD_AGENT_TIMEOUT", low))
            .build();

    assertEquals(value, family(config, spec).get("agent", fallback));
  }

  @Test
  void reportsFallbackOfFirstCallAsValueInUseWhenNoValueIsValid() {
    KeyFamily<Boolean> toggles =
        toggles(
            source(JVM_PROP, "DD_TRACE_INTEGRATION_KAFKA_ENABLED", "yes"),
            source(ENV, "DD_TRACE_KAFKA_ENABLED", "maybe"));

    assertTrue(toggles.get("kafka", true));
    assertFalse(toggles.get("kafka", false));
    assertEquals(
        asList(
            "DD_TRACE_KAFKA_ENABLED 1 DEFAULT true",
            "DD_TRACE_KAFKA_ENABLED 2 ENV maybe",
            "DD_TRACE_KAFKA_ENABLED 3 JVM_PROP yes",
            "DD_TRACE_KAFKA_ENABLED 4 DEFAULT true"),
        this.reporter.reports());
    assertEquals(
        asList(
            "invalid DD_TRACE_KAFKA_ENABLED yes JVM_PROP IllegalArgumentException",
            "invalid DD_TRACE_KAFKA_ENABLED maybe ENV IllegalArgumentException"),
        this.diagnostics.events);
  }

  @Test
  void reportsUndeclaredMembersOnce() {
    KeyFamily<Boolean> toggles = toggles(source(ENV, "DD_TRACE_UNKNOWN_ENABLED", "false"));

    assertFalse(toggles.get("unknown", true));
    assertFalse(toggles.get("unknown", true));
    assertEquals(
        singletonList("undeclared DD_TRACE_{name}_ENABLED DD_TRACE_UNKNOWN_ENABLED"),
        this.diagnostics.events);
  }

  @Test
  void buildTimeConfigRefusesRuntimeFamilies() {
    Config config = Config.builder().buildTime().build();
    KeyFamily<Boolean> toggles = family(config, toggles(Lifecycle.RUNTIME));

    assertRuntimeKeyAtBuildTime(
        BINDING, "DD_TRACE_KAFKA_ENABLED", () -> toggles.get("kafka", true));
  }

  @Test
  void refusesKeysBoundWithAnotherLifecycle() {
    Config config = config();
    KeySpec<Boolean> key =
        KeySpec.builder("DD_TRACE_KAFKA_ENABLED", Conversion.BOOLEAN)
            .defaultValue(true)
            .binding("MessagingConfig.kafkaEnabled()")
            .build();
    resolve(config, key);
    KeyFamily<Boolean> toggles = family(config, TOGGLES);

    ConfigLifecycleException exception =
        assertThrows(ConfigLifecycleException.class, () -> toggles.get("kafka", true));
    assertEquals(
        "DD_TRACE_KAFKA_ENABLED is bound as RUNTIME by MessagingConfig.kafkaEnabled() and as "
            + "BUILD_TIME by "
            + BINDING
            + ". Declare the same lifecycle on every binding of a key.",
        exception.getMessage());
  }

  @TableTest({
    "scenario         | live  | fallback | value | events                                     ",
    "built unset      | false | true     | true  | [ignored DD_TRACE_KAFKA_ENABLED true false]",
    "fallback of call | false | false    | false | []                                         ",
    "live unset       |       | true     | true  | []                                         "
  })
  void imageRuntimeReadsFrozenMembers(
      String live, boolean fallback, boolean value, List<String> events) {
    Config build = Config.builder().buildTime().build();
    family(build, TOGGLES).get("kafka", true);
    Config image =
        Config.builder()
            .sources(source(ENV, "DD_TRACE_KAFKA_ENABLED", live, "DD_TRACE_GRPC_ENABLED", "false"))
            .diagnostics(this.diagnostics)
            .frozenBuildTimeValues(freeze(build))
            .build();

    assertEquals(value, family(image, TOGGLES).get("kafka", fallback));
    assertFalse(family(image, TOGGLES).get("grpc", true));
    assertEquals(events, this.diagnostics.events);
  }

  private KeyFamily<Boolean> toggles(ConfigSource... sources) {
    return family(
        Config.builder()
            .sources(sources)
            .reporter(this.reporter)
            .diagnostics(this.diagnostics)
            .build(),
        TOGGLES);
  }

  private Config config() {
    return Config.builder().reporter(this.reporter).diagnostics(this.diagnostics).build();
  }

  private static FamilySpec<Boolean> toggles(Lifecycle lifecycle) {
    return FamilySpec.builder(PATTERN, Conversion.BOOLEAN)
        .member(
            "DD_TRACE_KAFKA_ENABLED",
            "DD_TRACE_INTEGRATION_KAFKA_ENABLED",
            "DD_INTEGRATION_KAFKA_ENABLED")
        .member("DD_TRACE_GRPC_ENABLED")
        .member("DD_TRACE_AKKA_HTTP_ENABLED")
        .lifecycle(lifecycle)
        .binding(BINDING)
        .build();
  }
}
