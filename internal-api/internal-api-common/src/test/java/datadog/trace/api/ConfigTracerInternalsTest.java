package datadog.trace.api;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_AGENTLESS_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_ENABLED;
import static datadog.trace.api.config.GeneralConfig.API_KEY;
import static datadog.trace.api.config.GeneralConfig.SPAN_BUILDER_REUSE_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TAG_NAME_UTF8_CACHE_SIZE;
import static datadog.trace.api.config.GeneralConfig.TAG_VALUE_UTF8_CACHE_SIZE;
import static datadog.trace.api.config.TracerConfig.CLOCK_SYNC_PERIOD;
import static datadog.trace.api.config.TracerConfig.SCOPE_DEPTH_LIMIT;
import static datadog.trace.api.config.TracerConfig.SCOPE_ITERATION_KEEP_ALIVE;
import static datadog.trace.api.config.TracerConfig.SCOPE_STRICT_MODE;
import static datadog.trace.api.config.TracerConfig.TRACE_BUILDER_TAGS_PRECEDENCE_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_DENSE_TAGS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_GIT_METADATA_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_RESOLVER_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_SERVICE_DISCOVERY_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

/** Tests that {@link Config} delegates to the tracer internals config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigTracerInternalsTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = SCOPE_DEPTH_LIMIT, value = "5")
  @WithConfig(key = SCOPE_STRICT_MODE, value = "true")
  @WithConfig(key = SCOPE_ITERATION_KEEP_ALIVE, value = "1")
  @WithConfig(key = CLOCK_SYNC_PERIOD, value = "10")
  @WithConfig(key = TRACE_RESOLVER_ENABLED, value = "false")
  @WithConfig(key = TRACE_BUILDER_TAGS_PRECEDENCE_ENABLED, value = "true")
  @WithConfig(key = SPAN_BUILDER_REUSE_ENABLED, value = "false")
  @WithConfig(key = TRACE_DENSE_TAGS_ENABLED, value = "true")
  @WithConfig(key = TAG_NAME_UTF8_CACHE_SIZE, value = "-1")
  @WithConfig(key = TAG_VALUE_UTF8_CACHE_SIZE, value = "16")
  @WithConfig(key = TRACE_GIT_METADATA_ENABLED, value = "false")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertEquals(5, config.getScopeDepthLimit());
    assertTrue(config.isScopeStrictMode());
    assertEquals(1, config.getScopeIterationKeepAlive());
    assertEquals(10, config.getClockSyncPeriod());
    assertFalse(config.isTraceResolverEnabled());
    assertTrue(config.isTraceBuilderTagsPrecedenceEnabled());
    assertFalse(config.isSpanBuilderReuseEnabled());
    assertTrue(config.isTraceDenseTagsEnabled());
    assertEquals(0, config.getTagNameUtf8CacheSize());
    assertEquals(16, config.getTagValueUtf8CacheSize());
    assertFalse(config.isTraceGitMetadataEnabled());
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertEquals(100, config.getScopeDepthLimit());
    assertFalse(config.isScopeStrictMode());
    assertEquals(30, config.getScopeIterationKeepAlive());
    assertEquals(30, config.getClockSyncPeriod());
    assertTrue(config.isTraceResolverEnabled());
    assertFalse(config.isTraceBuilderTagsPrecedenceEnabled());
    assertTrue(config.isSpanBuilderReuseEnabled());
    assertFalse(config.isTraceDenseTagsEnabled());
    assertEquals(128, config.getTagNameUtf8CacheSize());
    assertEquals(384, config.getTagValueUtf8CacheSize());
    assertTrue(config.isTraceGitMetadataEnabled());
    assertTrue(config.isServiceDiscoveryEnabled());
  }

  @TableTest({
    "scenario                     | ciVisibility | agentless | serviceDiscovery | expected",
    "default                      | false        | false     |                  | true    ",
    "disabled                     | false        | false     | false            | false   ",
    "CI Visibility with agent     | true         | false     |                  | true    ",
    "CI Visibility agentless      | true         | true      |                  | false   ",
    "enabled over agentless       | true         | true      | true             | true    ",
    "invalid falls back           | true         | true      | perhaps          | false   ",
    "numeric enabled in agentless | true         | true      | 1                | true    "
  })
  void defaultsTheServiceDiscoveryFromTheCiVisibilityAgentlessMode(
      boolean ciVisibility,
      boolean agentless,
      @Nullable String serviceDiscovery,
      boolean expected) {
    Properties properties = new Properties();
    properties.setProperty(CIVISIBILITY_ENABLED, String.valueOf(ciVisibility));
    properties.setProperty(CIVISIBILITY_AGENTLESS_ENABLED, String.valueOf(agentless));
    properties.setProperty(API_KEY, "123456789");
    if (serviceDiscovery != null) {
      properties.setProperty(TRACE_SERVICE_DISCOVERY_ENABLED, serviceDiscovery);
    }

    Config config = Config.get(properties);

    assertEquals(expected, config.isServiceDiscoveryEnabled());
    assertEquals(
        serviceDiscovery == null || "perhaps".equals(serviceDiscovery)
            ? null
            : Boolean.valueOf(expected),
        config.getTracerInternalsConfig().configuredServiceDiscoveryEnabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(SCOPE_DEPTH_LIMIT, "7");

    Config config = Config.get(properties);

    assertEquals(7, config.getTracerInternalsConfig().scopeDepthLimit());
    assertEquals(100, Config.get().getTracerInternalsConfig().scopeDepthLimit());
  }
}
