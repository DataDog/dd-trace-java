package datadog.trace.api.stats;

import static datadog.config.test.ConfigAssertions.assertRuntimeKeyAtBuildTime;
import static datadog.trace.api.stats.TraceStatsConfig.TRACE_STATS_CONFIG_DESC;
import static java.util.Arrays.asList;
import static java.util.Collections.emptySet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import java.util.HashSet;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class TraceStatsConfigTest {
  private static final boolean TIGHT_HEAP = Runtime.getRuntime().maxMemory() < 128L * 1024 * 1024;

  @Test
  void readsDeclaredDefaults() {
    TraceStatsConfig config = TestConfigs.create(TRACE_STATS_CONFIG_DESC);

    assertTrue(config.computationEnabled());
    assertFalse(config.ignoreAgentVersion());
    assertFalse(config.bufferingEnabled());
    assertEquals(emptySet(), config.ignoredResources());
    assertEquals(emptySet(), config.additionalTags());
  }

  @Test
  void sizesTheDefaultsWithTheHeap() {
    TraceStatsConfig config = TestConfigs.create(TRACE_STATS_CONFIG_DESC);

    assertEquals(TIGHT_HEAP ? 256 : 2048, config.maxAggregates());
    assertEquals(TIGHT_HEAP ? 64 * 64 : 128 * 64, config.maxPending());
    assertEquals(TIGHT_HEAP ? 256 : 2048, TraceStatsConfig.defaultMaxAggregates());
    assertEquals(TIGHT_HEAP ? 64 : 128, TraceStatsConfig.defaultMaxPending());
  }

  @Test
  void readsConfiguredValues() {
    TraceStatsConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_STATS_COMPUTATION_ENABLED", "false")
            .set("DD_TRACE_STATS_COMPUTATION_IGNORE_AGENT_VERSION", "true")
            .set("DD_TRACE_TRACER_METRICS_BUFFERING_ENABLED", "true")
            .set("DD_TRACE_STATS_CARDINALITY_LIMIT", "500")
            .set("DD_TRACE_TRACER_METRICS_MAX_PENDING", "10")
            .set("DD_TRACE_TRACER_METRICS_IGNORED_RESOURCES", "GET /health, SELECT 1")
            .set("DD_TRACE_STATS_ADDITIONAL_TAGS", "peer.hostname,messaging.system")
            .build()
            .load(TRACE_STATS_CONFIG_DESC);

    assertFalse(config.computationEnabled());
    assertTrue(config.ignoreAgentVersion());
    assertTrue(config.bufferingEnabled());
    assertEquals(500, config.maxAggregates());
    assertEquals(640, config.maxPending());
    assertEquals(new HashSet<>(asList("GET /health", "SELECT 1")), config.ignoredResources());
    assertEquals(
        new HashSet<>(asList("peer.hostname", "messaging.system")), config.additionalTags());
  }

  @TableTest({
    "scenario | primary | alias | expected",
    "unset    |         |       | true    ",
    "alias    |         | false | false   ",
    "primary  | false   | true  | false   ",
    "numeric  | 0       |       | false   ",
    "invalid  | maybe   | false | true    "
  })
  void readsTheComputationSwitchWithItsAlias(
      @Nullable String primary, @Nullable String alias, boolean expected) {
    TraceStatsConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_STATS_COMPUTATION_ENABLED", primary)
            .set("DD_TRACE_TRACER_METRICS_ENABLED", alias)
            .build()
            .load(TRACE_STATS_CONFIG_DESC);

    assertEquals(expected, config.computationEnabled());
  }

  @TableTest({
    "scenario | primary | alias | expected",
    "alias    |         | 300   | 300     ",
    "primary  | 400     | 300   | 400     "
  })
  void readsTheMaxAggregatesWithItsAlias(
      @Nullable String primary, @Nullable String alias, int expected) {
    TraceStatsConfig config =
        TestConfigs.builder()
            .set("DD_TRACE_STATS_CARDINALITY_LIMIT", primary)
            .set("DD_TRACE_TRACER_METRICS_MAX_AGGREGATES", alias)
            .build()
            .load(TRACE_STATS_CONFIG_DESC);

    assertEquals(expected, config.maxAggregates());
  }

  @TableTest({
    "scenario          | value      | expected  ",
    "batches           | 4096       | 262144    ",
    "zero              | 0          | 0         ",
    "negative          | -1         | -64       ",
    "largest unwrapped | 33554431   | 2147483584",
    "clamped           | 33554432   | 2147483639",
    "max int           | 2147483647 | 2147483639"
  })
  void multipliesAndClampsTheMaxPending(String value, int expected) {
    TraceStatsConfig config =
        TestConfigs.create(TRACE_STATS_CONFIG_DESC, "DD_TRACE_TRACER_METRICS_MAX_PENDING", value);

    assertEquals(expected, config.maxPending());
  }

  @Test
  void skipsAnInvalidMaxPending() {
    TraceStatsConfig config =
        TestConfigs.create(TRACE_STATS_CONFIG_DESC, "DD_TRACE_TRACER_METRICS_MAX_PENDING", "many");

    assertEquals(TraceStatsConfig.defaultMaxPending() * 64, config.maxPending());
  }

  @TableTest({
    "scenario        | field           | key                                              | value     | expected",
    "unset           | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        |           | 1024    ",
    "positive        | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | 256       | 256     ",
    "zero            | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | 0         | 1024    ",
    "negative        | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | -5        | 1024    ",
    "at max          | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | 65536     | 65536   ",
    "above max       | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | 65537     | 1024    ",
    "heap exhausting | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | 500000000 | 1024    ",
    "invalid         | resource        | DD_TRACE_STATS_RESOURCE_CARDINALITY_LIMIT        | many      | 1024    ",
    "http endpoint   | http_endpoint   | DD_TRACE_STATS_HTTP_ENDPOINT_CARDINALITY_LIMIT   | 32        | 32      ",
    "peer tags       | peer_tags       | DD_TRACE_STATS_PEER_TAGS_CARDINALITY_LIMIT       | 64        | 64      ",
    "additional tags | additional_tags | DD_TRACE_STATS_ADDITIONAL_TAGS_CARDINALITY_LIMIT | 10        | 10      "
  })
  void readsTheFieldCardinalityLimits(
      String field, String key, @Nullable String value, int expected) {
    TraceStatsConfig config = TestConfigs.create(TRACE_STATS_CONFIG_DESC, key, value);

    assertEquals(expected, config.cardinalityLimit(field, 1024));
  }

  @Test
  void exposesUnmodifiableSets() {
    TraceStatsConfig config =
        TestConfigs.create(TRACE_STATS_CONFIG_DESC, "DD_TRACE_STATS_ADDITIONAL_TAGS", "a,b");

    assertThrows(UnsupportedOperationException.class, () -> config.additionalTags().add("c"));
  }

  @Test
  void holdsNoBuildTimeSetting() {
    TraceStatsConfig config =
        TestConfigs.builder().buildTime().build().load(TRACE_STATS_CONFIG_DESC);

    assertRuntimeKeyAtBuildTime(
        "TraceStatsConfig.computationEnabled()",
        "DD_TRACE_STATS_COMPUTATION_ENABLED",
        config::computationEnabled);
    assertRuntimeKeyAtBuildTime(
        "TraceStatsConfig.maxAggregates()",
        "DD_TRACE_STATS_CARDINALITY_LIMIT",
        config::maxAggregates);
  }
}
