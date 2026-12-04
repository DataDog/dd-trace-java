package datadog.trace.api.instrumentation;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.environment.JavaVirtualMachine.isJavaVersionAtLeast;
import static datadog.trace.api.Platform.isNativeImageBuilder;
import static datadog.trace.api.ResolverCacheConfig.LARGE;
import static datadog.trace.api.ResolverCacheConfig.MEMOS;
import static datadog.trace.api.instrumentation.InstrumentationConfig.INSTRUMENTATION_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.Config;
import datadog.config.ConfigDiagnostics;
import datadog.config.source.MapConfigSource;
import datadog.config.test.TestConfigs;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class InstrumentationConfigTest {
  @Test
  void readsDeclaredDefaults() {
    InstrumentationConfig config = TestConfigs.create(INSTRUMENTATION_CONFIG_DESC);

    assertTrue(config.integrationsEnabled());
    assertEquals(emptyMap(), config.traceMethods());
    assertEquals(emptyList(), config.excludedClasses());
    assertNull(config.excludedClassesFile());
    assertEquals(emptySet(), config.excludedClassLoaders());
    assertEquals(emptyList(), config.excludedCodeSources());
    assertEquals(emptySet(), config.deferredClassLoaders());
    assertNull(config.deferIntegrationsUntil());
    assertEquals(MEMOS, config.resolverCacheConfig());
    assertNull(config.resolverCacheDir());
    assertFalse(config.resolverNamesAreUnique());
    assertTrue(config.resolverUseLoadClass());
    assertNull(config.resolverUseUrlCaches());
    assertEquals(300, config.resolverResetInterval());
    assertTrue(config.runtimeContextFieldInjection());
    assertTrue(config.serialVersionUIDFieldInjection());
    assertTrue(config.legacyContextManagerEnabled());
  }

  @Test
  void defaultsPlatformDependentKeysToThePlatform() {
    InstrumentationConfig config = TestConfigs.create(INSTRUMENTATION_CONFIG_DESC);

    assertEquals(!isNativeImageBuilder(), config.resolverSimpleMethodGraph());
    assertEquals(!isJavaVersionAtLeast(17), config.runtimeContextMapPerStore());
  }

  @Test
  void readsConfiguredPlatformDependentKeys() {
    InstrumentationConfig config =
        TestConfigs.create(
            INSTRUMENTATION_CONFIG_DESC,
            "DD_RESOLVER_SIMPLE_METHOD_GRAPH",
            String.valueOf(isNativeImageBuilder()),
            "DD_TRACE_RUNTIME_CONTEXT_MAP_PER_STORE",
            String.valueOf(isJavaVersionAtLeast(17)));

    assertEquals(isNativeImageBuilder(), config.resolverSimpleMethodGraph());
    assertEquals(isJavaVersionAtLeast(17), config.runtimeContextMapPerStore());
  }

  @Test
  void readsConfiguredValues() {
    InstrumentationConfig config =
        TestConfigs.builder()
            .set("DD_INTEGRATIONS_ENABLED", "false")
            .set("DD_TRACE_METHODS", "com.example.Foo[bar,baz];com.example.Qux[*]")
            .set("DD_TRACE_CLASSES_EXCLUDE", " com.example.*, com.other.Bar ")
            .set("DD_TRACE_CLASSES_EXCLUDE_FILE", "/tmp/excludes")
            .set("DD_TRACE_CLASSLOADERS_EXCLUDE", "com.example.Loader,com.example.Loader")
            .set("DD_TRACE_CODESOURCES_EXCLUDE", "a.jar,,b.jar")
            .set("DD_TRACE_CLASSLOADERS_DEFER", "com.example.Deferred")
            .set("DD_EXPERIMENTAL_DEFER_INTEGRATIONS_UNTIL", "10s")
            .set("DD_RESOLVER_CACHE_CONFIG", "large")
            .set("DD_RESOLVER_CACHE_DIR", "/tmp/cache")
            .set("DD_RESOLVER_NAMES_ARE_UNIQUE", "true")
            .set("DD_RESOLVER_USE_LOADCLASS", "false")
            .set("DD_RESOLVER_USE_URL_CACHES", "false")
            .set("DD_RESOLVER_RESET_INTERVAL", "60")
            .set("DD_TRACE_RUNTIME_CONTEXT_FIELD_INJECTION", "false")
            .set("DD_TRACE_SERIALVERSIONUID_FIELD_INJECTION", "false")
            .set("DD_LEGACY_CONTEXT_MANAGER_ENABLED", "false")
            .build()
            .load(INSTRUMENTATION_CONFIG_DESC);

    assertFalse(config.integrationsEnabled());
    Map<String, Object> traceMethods = new HashMap<>();
    traceMethods.put("com.example.Foo", new LinkedHashSet<>(asList("bar", "baz")));
    traceMethods.put("com.example.Qux", singleton("*"));
    assertEquals(traceMethods, config.traceMethods());
    assertEquals(asList("com.example.*", "com.other.Bar"), config.excludedClasses());
    assertEquals("/tmp/excludes", config.excludedClassesFile());
    assertEquals(singleton("com.example.Loader"), config.excludedClassLoaders());
    assertEquals(asList("a.jar", "", "b.jar"), config.excludedCodeSources());
    assertEquals(singleton("com.example.Deferred"), config.deferredClassLoaders());
    assertEquals("10s", config.deferIntegrationsUntil());
    assertEquals(LARGE, config.resolverCacheConfig());
    assertEquals("/tmp/cache", config.resolverCacheDir());
    assertTrue(config.resolverNamesAreUnique());
    assertFalse(config.resolverUseLoadClass());
    assertEquals(false, config.resolverUseUrlCaches());
    assertEquals(60, config.resolverResetInterval());
    assertFalse(config.runtimeContextFieldInjection());
    assertFalse(config.serialVersionUIDFieldInjection());
    assertFalse(config.legacyContextManagerEnabled());
  }

  @Test
  void readsBlankListsAsEmpty() {
    InstrumentationConfig config =
        TestConfigs.create(
            INSTRUMENTATION_CONFIG_DESC,
            "DD_TRACE_CLASSES_EXCLUDE",
            " ",
            "DD_TRACE_CLASSLOADERS_DEFER",
            "");

    assertEquals(emptyList(), config.excludedClasses());
    assertEquals(emptySet(), config.deferredClassLoaders());
  }

  @TableTest({
    "scenario             | key                                | value   | defaultEnabled | expected",
    "unset, enabled       |                                    |         | true           | true    ",
    "unset, disabled      |                                    |         | false          | false   ",
    "trace spelling       | DD_TRACE_KAFKA_ENABLED             | false   | true           | false   ",
    "integration spelling | DD_TRACE_INTEGRATION_KAFKA_ENABLED | false   | true           | false   ",
    "short spelling       | DD_INTEGRATION_KAFKA_ENABLED       | false   | true           | false   ",
    "enables              | DD_INTEGRATION_KAFKA_ENABLED       | true    | false          | true    ",
    "invalid is skipped   | DD_TRACE_KAFKA_ENABLED             | invalid | true           | true    "
  })
  void readsEachToggleSpelling(
      @Nullable String key, @Nullable String value, boolean defaultEnabled, boolean expected) {
    TestConfigs.Builder builder = TestConfigs.builder();
    if (key != null) {
      builder.set(key, value);
    }
    InstrumentationConfig config = builder.build().load(INSTRUMENTATION_CONFIG_DESC);

    assertEquals(expected, config.integrationEnabled(singletonList("kafka"), defaultEnabled));
  }

  /**
   * Inside a source, the trace spelling wins over the integration one, which wins over the short
   * one; any spelling of a higher source wins over the lower ones.
   */
  @TableTest({
    "scenario                | trace | integration | short | envTrace | expected",
    "trace over integration  | true  | false       |       |          | true    ",
    "trace over short        | false |             | true  |          | false   ",
    "integration over short  |       | true        | false |          | true    ",
    "property alias over env |       |             | true  | false    | true    ",
    "env when no property    |       |             |       | true     | true    "
  })
  void resolvesSpellingsInPrecedenceOrder(
      @Nullable String trace,
      @Nullable String integration,
      @Nullable String shortSpelling,
      @Nullable String envTrace,
      boolean expected) {
    Map<String, String> properties = new HashMap<>();
    putIfSet(properties, "DD_TRACE_KAFKA_ENABLED", trace);
    putIfSet(properties, "DD_TRACE_INTEGRATION_KAFKA_ENABLED", integration);
    putIfSet(properties, "DD_INTEGRATION_KAFKA_ENABLED", shortSpelling);
    Map<String, String> environment = new HashMap<>();
    putIfSet(environment, "DD_TRACE_KAFKA_ENABLED", envTrace);
    Config config =
        Config.builder()
            .sources(
                new MapConfigSource(properties, JVM_PROP), new MapConfigSource(environment, ENV))
            .build();

    assertEquals(
        expected,
        config.load(INSTRUMENTATION_CONFIG_DESC).integrationEnabled(singletonList("kafka"), false));
  }

  private static void putIfSet(Map<String, String> values, String name, @Nullable String value) {
    if (value != null) {
      values.put(name, value);
    }
  }

  @TableTest({
    "scenario                  | grpc  | netty | defaultEnabled | expected",
    "default on, none set      |       |       | true           | true    ",
    "default on, one disables  | false |       | true           | false   ",
    "default on, one enables   | true  |       | true           | true    ",
    "default off, none set     |       |       | false          | false   ",
    "default off, one enables  |       | true  | false          | true    ",
    "default off, one disables | false | true  | false          | true    "
  })
  void combinesTheTogglesOfAllNames(
      @Nullable String grpc, @Nullable String netty, boolean defaultEnabled, boolean expected) {
    InstrumentationConfig config =
        TestConfigs.create(
            INSTRUMENTATION_CONFIG_DESC,
            "DD_TRACE_GRPC_ENABLED",
            grpc,
            "DD_TRACE_NETTY_ENABLED",
            netty);

    assertEquals(expected, config.integrationEnabled(asList("grpc", "netty"), defaultEnabled));
  }

  @Test
  void normalizesNames() {
    InstrumentationConfig config =
        TestConfigs.create(INSTRUMENTATION_CONFIG_DESC, "DD_TRACE_GRPC_MESSAGE_ENABLED", "false");

    assertFalse(config.integrationEnabled(singletonList("grpc-message"), true));
    assertFalse(config.integrationEnabled(singletonList("grpc.message"), true));
  }

  /** An undeclared name reads its trace spelling only, as it has no declared alias. */
  @Test
  void readsUndeclaredNamesWithoutAliases() {
    List<String> undeclared = new ArrayList<>();
    ConfigDiagnostics diagnostics =
        new ConfigDiagnostics() {
          @Override
          public void undeclaredFamilyMember(String pattern, String name) {
            undeclared.add(name);
          }
        };
    InstrumentationConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_CUSTOM_ENABLED", "false")
            .set("DD_INTEGRATION_OTHER_ENABLED", "false")
            .diagnostics(diagnostics)
            .build()
            .load(INSTRUMENTATION_CONFIG_DESC);

    assertFalse(config.integrationEnabled(singletonList("custom"), true));
    assertTrue(config.integrationEnabled(singletonList("other"), true));
    assertEquals(asList("DD_TRACE_CUSTOM_ENABLED", "DD_TRACE_OTHER_ENABLED"), undeclared);
  }

  @Test
  void readsEverySettingFromABuildTimeConfig() {
    InstrumentationConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_KAFKA_ENABLED", "false")
            .set("DD_TRACE_CLASSES_EXCLUDE", "com.example.*")
            .buildTime()
            .build()
            .load(INSTRUMENTATION_CONFIG_DESC);

    assertFalse(config.integrationEnabled(singletonList("kafka"), true));
    assertTrue(config.integrationsEnabled());
    assertEquals(singletonList("com.example.*"), config.excludedClasses());
    assertEquals(MEMOS, config.resolverCacheConfig());
    assertEquals(300, config.resolverResetInterval());
    assertTrue(config.legacyContextManagerEnabled());
  }
}
