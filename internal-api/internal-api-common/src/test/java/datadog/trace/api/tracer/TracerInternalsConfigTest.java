package datadog.trace.api.tracer;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.tracer.TracerInternalsConfig.TRACER_INTERNALS_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class TracerInternalsConfigTest {
  @Test
  void readsDeclaredDefaults() {
    TracerInternalsConfig config = TestConfigs.create(TRACER_INTERNALS_CONFIG_DESC);

    assertEquals(100, config.scopeDepthLimit());
    assertFalse(config.scopeStrictMode());
    assertEquals(30, config.scopeIterationKeepAlive());
    assertEquals(30, config.clockSyncPeriod());
    assertTrue(config.resolverEnabled());
    assertFalse(config.builderTagsPrecedenceEnabled());
    assertTrue(config.spanBuilderReuseEnabled());
    assertFalse(config.denseTagsEnabled());
    assertEquals(128, config.tagNameUtf8CacheSize());
    assertEquals(384, config.tagValueUtf8CacheSize());
    assertTrue(config.gitMetadataEnabled());
    assertNull(config.configuredServiceDiscoveryEnabled());
  }

  @Test
  void readsConfiguredValues() {
    TracerInternalsConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_SCOPE_DEPTH_LIMIT", "0")
            .set("DD_TRACE_SCOPE_STRICT_MODE", "true")
            .set("DD_TRACE_SCOPE_ITERATION_KEEP_ALIVE", "1")
            .set("DD_TRACE_CLOCK_SYNC_PERIOD", "10")
            .set("DD_TRACE_RESOLVER_ENABLED", "false")
            .set("DD_TRACE_BUILDER_TAGS_PRECEDENCE_ENABLED", "true")
            .set("DD_SPAN_BUILDER_REUSE_ENABLED", "false")
            .set("DD_TRACE_EXPERIMENTAL_DENSE_TAGS_ENABLED", "true")
            .set("DD_TAG_NAME_UTF8_CACHE_SIZE", "64")
            .set("DD_TAG_VALUE_UTF8_CACHE_SIZE", "256")
            .set("DD_TRACE_GIT_METADATA_ENABLED", "false")
            .set("DD_TRACE_SERVICE_DISCOVERY_ENABLED", "false")
            .build()
            .load(TRACER_INTERNALS_CONFIG_DESC);

    assertEquals(0, config.scopeDepthLimit());
    assertTrue(config.scopeStrictMode());
    assertEquals(1, config.scopeIterationKeepAlive());
    assertEquals(10, config.clockSyncPeriod());
    assertFalse(config.resolverEnabled());
    assertTrue(config.builderTagsPrecedenceEnabled());
    assertFalse(config.spanBuilderReuseEnabled());
    assertTrue(config.denseTagsEnabled());
    assertEquals(64, config.tagNameUtf8CacheSize());
    assertEquals(256, config.tagValueUtf8CacheSize());
    assertFalse(config.gitMetadataEnabled());
    assertEquals(Boolean.FALSE, config.configuredServiceDiscoveryEnabled());
  }

  @TableTest({
    "scenario | nameSize | valueSize | expectedName | expectedValue",
    "default  |          |           | 128          | 384          ",
    "zero     | 0        | 0         | 0            | 0            ",
    "negative | -5       | -1        | 0            | 0            ",
    "invalid  | big      | huge      | 128          | 384          "
  })
  void clampsTheUtf8CacheSizes(
      @Nullable String nameSize, @Nullable String valueSize, int expectedName, int expectedValue) {
    TracerInternalsConfig config =
        TestConfigs.builder()
            .set("DD_TAG_NAME_UTF8_CACHE_SIZE", nameSize)
            .set("DD_TAG_VALUE_UTF8_CACHE_SIZE", valueSize)
            .build()
            .load(TRACER_INTERNALS_CONFIG_DESC);

    assertEquals(expectedName, config.tagNameUtf8CacheSize());
    assertEquals(expectedValue, config.tagValueUtf8CacheSize());
  }

  @TableTest({
    "scenario   | value   | expected",
    "unset      |         |         ",
    "true       | true    | true    ",
    "numeric    | 0       | false   ",
    "upper case | TRUE    | true    ",
    "invalid    | perhaps |         "
  })
  void readsTheServiceDiscoveryAsSet(@Nullable String value, @Nullable Boolean expected) {
    TracerInternalsConfig config =
        TestConfigs.create(
            TRACER_INTERNALS_CONFIG_DESC, "DD_TRACE_SERVICE_DISCOVERY_ENABLED", value);

    assertEquals(expected, config.configuredServiceDiscoveryEnabled());
  }

  @Test
  void readsTheStaticSettingsFromABuildTimeConfig() {
    TracerInternalsConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_EXPERIMENTAL_DENSE_TAGS_ENABLED", "true")
            .set("DD_TRACE_SCOPE_ITERATION_KEEP_ALIVE", "5")
            .set("DD_SPAN_BUILDER_REUSE_ENABLED", "false")
            .set("DD_TAG_NAME_UTF8_CACHE_SIZE", "16")
            .set("DD_TAG_VALUE_UTF8_CACHE_SIZE", "32")
            .buildTime()
            .build()
            .load(TRACER_INTERNALS_CONFIG_DESC);

    assertTrue(config.denseTagsEnabled());
    assertEquals(5, config.scopeIterationKeepAlive());
    assertFalse(config.spanBuilderReuseEnabled());
    assertEquals(16, config.tagNameUtf8CacheSize());
    assertEquals(32, config.tagValueUtf8CacheSize());
    assertRuntimeKeyAtBuildTime(
        "TracerInternalsConfig.scopeDepthLimit()",
        "DD_TRACE_SCOPE_DEPTH_LIMIT",
        config::scopeDepthLimit);
    assertRuntimeKeyAtBuildTime(
        "TracerInternalsConfig.configuredServiceDiscoveryEnabled()",
        "DD_TRACE_SERVICE_DISCOVERY_ENABLED",
        config::configuredServiceDiscoveryEnabled);
  }
}
