package datadog.trace.api;

import static datadog.trace.api.config.GeneralConfig.APM_TRACING_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACER_METRICS_BUFFERING_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACER_METRICS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACER_METRICS_IGNORED_RESOURCES;
import static datadog.trace.api.config.GeneralConfig.TRACER_METRICS_MAX_AGGREGATES;
import static datadog.trace.api.config.GeneralConfig.TRACER_METRICS_MAX_PENDING;
import static datadog.trace.api.config.GeneralConfig.TRACE_STATS_CARDINALITY_LIMIT;
import static datadog.trace.api.config.GeneralConfig.TRACE_STATS_COMPUTATION_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACE_STATS_COMPUTATION_IGNORE_AGENT_VERSION;
import static datadog.trace.api.config.GeneralConfig.TRACE_STATS_RESOURCE_CARDINALITY_LIMIT;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} delegates to the trace stats config group. */
@ExtendWith(WithConfigExtension.class)
class ConfigTraceStatsTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = TRACE_STATS_COMPUTATION_ENABLED, value = "false")
  @WithConfig(key = TRACE_STATS_COMPUTATION_IGNORE_AGENT_VERSION, value = "true")
  @WithConfig(key = TRACER_METRICS_BUFFERING_ENABLED, value = "true")
  @WithConfig(key = TRACE_STATS_CARDINALITY_LIMIT, value = "100")
  @WithConfig(key = TRACER_METRICS_MAX_PENDING, value = "2")
  @WithConfig(key = TRACER_METRICS_IGNORED_RESOURCES, value = "GET /health")
  @WithConfig(key = TRACE_STATS_RESOURCE_CARDINALITY_LIMIT, value = "50")
  void readsSettingsFromTheGroup() {
    Config config = Config.get();

    assertFalse(config.isTracerMetricsEnabled());
    assertTrue(config.isTracerMetricsIgnoreAgentVersion());
    assertTrue(config.isTracerMetricsBufferingEnabled());
    assertEquals(100, config.getTracerMetricsMaxAggregates());
    assertEquals(128, config.getTracerMetricsMaxPending());
    assertEquals(singleton("GET /health"), config.getMetricsIgnoredResources());
    assertEquals(50, config.getTraceStatsCardinalityLimit("resource", 1024));
  }

  @Test
  @SuppressWarnings("deprecation")
  void readsTheDefaults() {
    Config config = Config.get();

    assertTrue(config.isTracerMetricsEnabled());
    assertFalse(config.isTracerMetricsIgnoreAgentVersion());
    assertFalse(config.isTracerMetricsBufferingEnabled());
    assertEquals(emptySet(), config.getMetricsIgnoredResources());
    assertEquals(1024, config.getTraceStatsCardinalityLimit("resource", 1024));
  }

  @Test
  @WithConfig(key = TRACER_METRICS_ENABLED, value = "false")
  @WithConfig(key = TRACER_METRICS_MAX_AGGREGATES, value = "300")
  void readsTheAliases() {
    Config config = Config.get();

    assertFalse(config.isTracerMetricsEnabled());
    assertEquals(300, config.getTraceStatsConfig().maxAggregates());
  }

  @Test
  @WithConfig(key = APM_TRACING_ENABLED, value = "false")
  void disablesTheStatsWithoutApmTracing() {
    Config config = Config.get();

    assertTrue(config.getTraceStatsConfig().computationEnabled());
    assertFalse(config.isTracerMetricsEnabled());
  }

  @Test
  void exposesTheSettingsWithPropertyOverrides() {
    Properties properties = new Properties();
    properties.setProperty(TRACER_METRICS_MAX_PENDING, "3");

    Config config = Config.get(properties);

    assertEquals(192, config.getTraceStatsConfig().maxPending());
    assertNotEquals(192, Config.get().getTraceStatsConfig().maxPending());
  }
}
