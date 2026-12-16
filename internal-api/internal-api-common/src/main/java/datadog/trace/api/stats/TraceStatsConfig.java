package datadog.trace.api.stats;

import static java.util.Collections.emptySet;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.ConfigKeyFamily;
import datadog.config.Derived;
import datadog.config.KeyFamily;
import java.util.Set;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The settings of the trace stats computed by the tracer, also known as tracer metrics: the
 * activation, the sizes of the aggregation, the ignored resources, the additional tags and the
 * cardinality limits of the aggregated fields.
 */
@ConfigGroup
public abstract class TraceStatsConfig {
  /** The key of the trace stats settings, to load them from a config. */
  public static final ConfigGroupKey<TraceStatsConfig> TRACE_STATS_CONFIG_DESC =
      TraceStatsConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(TraceStatsConfig.class);

  // Historical conflating-Batch size; used to translate TRACER_METRICS_MAX_PENDING (configured in
  // legacy batch units) into the new per-SpanSnapshot inbox capacity.
  private static final int LEGACY_BATCH_SIZE = 64;

  // Practical upper bound on Object[] allocations. Sits a few bytes below Integer.MAX_VALUE
  // because the JVM reserves header slack on array allocations; matches the JDK's own
  // {@code java.util.ArraysSupport.SOFT_MAX_ARRAY_LENGTH} convention. Used to clamp computed
  // capacities that feed into array-backed collections.
  private static final int MAX_SAFE_ARRAY_SIZE = Integer.MAX_VALUE - 8;

  /**
   * Upper bound for configured client-stats cardinality limits. Handlers allocate their lookup
   * tables lazily and grow them as they see more distinct values. This bound limits how large those
   * tables can grow during aggregation, even if a much larger limit is configured. It stays far
   * above any useful setting: the highest built-in default is 1024, and the aggregate table itself
   * caps at a few thousand rows, so a larger per-key budget cannot produce more aggregate rows
   * anyway.
   */
  private static final int MAX_CARDINALITY_LIMIT = 1 << 16;

  /**
   * Tells whether the tracer computes trace stats, as set. {@link
   * datadog.trace.api.Config#isTracerMetricsEnabled()} also requires APM tracing enabled.
   *
   * @return whether the stats computation is enabled
   */
  @ConfigKey("DD_TRACE_STATS_COMPUTATION_ENABLED")
  public abstract boolean computationEnabled();

  /**
   * Tells whether the stats are computed whatever the version of the agent.
   *
   * @return whether the agent version is ignored
   */
  @ConfigKey("DD_TRACE_STATS_COMPUTATION_IGNORE_AGENT_VERSION")
  public abstract boolean ignoreAgentVersion();

  /**
   * Tells whether the stats payloads are buffered before they are sent to the agent.
   *
   * @return whether the buffering is enabled
   */
  @ConfigKey("DD_TRACE_TRACER_METRICS_BUFFERING_ENABLED")
  public abstract boolean bufferingEnabled();

  /**
   * Returns the maximum number of aggregates per reporting interval.
   *
   * @return the limit, {@code 2048} by default, or {@code 256} with a heap under 128 MB
   */
  @ConfigKey(value = "DD_TRACE_STATS_CARDINALITY_LIMIT", defaultMethod = "defaultMaxAggregates")
  public abstract int maxAggregates();

  @ConfigKey(value = "DD_TRACE_TRACER_METRICS_MAX_PENDING", defaultMethod = "defaultMaxPending")
  abstract int configuredMaxPending();

  @ConfigKey("DD_TRACE_TRACER_METRICS_IGNORED_RESOURCES")
  @Nullable
  abstract Set<String> configuredIgnoredResources();

  @ConfigKey("DD_TRACE_STATS_ADDITIONAL_TAGS")
  @Nullable
  abstract Set<String> configuredAdditionalTags();

  @ConfigKeyFamily("DD_TRACE_STATS_{name}_CARDINALITY_LIMIT")
  abstract KeyFamily<Integer> fieldCardinalityLimits();

  /**
   * Returns the capacity of the inbox of the span snapshots to aggregate.
   *
   * @return the configured number of legacy batches times {@code 64}, at most {@code
   *     Integer.MAX_VALUE - 8}
   */
  @Derived
  public int maxPending() {
    /*
     * TRACER_METRICS_MAX_PENDING historically counted conflating Batch slots (~64 spans per batch
     * via Batch.MAX_BATCH_SIZE). The inbox now holds 1 SpanSnapshot per metrics-eligible span, so
     * we multiply the configured value by the legacy batch size to preserve the effective
     * span-throughput capacity for any existing customer override (e.g. a configured 4096 still
     * means "~262144 spans before drops", same as before).
     *
     * Long-promote the multiplication and clamp to MAX_SAFE_ARRAY_SIZE so an absurd customer
     * override (>= ~33M) can't silently wrap to a negative int. MAX_SAFE_ARRAY_SIZE sits a few
     * bytes below Integer.MAX_VALUE because the JVM reserves header slack on array allocations;
     * see java.util.ArraysSupport.SOFT_MAX_ARRAY_LENGTH for the same convention.
     */
    long requestedMaxPending = (long) configuredMaxPending() * LEGACY_BATCH_SIZE;
    return (int) Math.min(requestedMaxPending, MAX_SAFE_ARRAY_SIZE);
  }

  /**
   * Returns the resources whose spans are left out of the stats.
   *
   * @return the unmodifiable resource names
   */
  @Derived
  public Set<String> ignoredResources() {
    Set<String> resources = configuredIgnoredResources();
    return resources != null ? resources : emptySet();
  }

  /**
   * Returns the span tags added to the aggregation keys, as set. {@link
   * datadog.trace.api.Config#getTraceStatsAdditionalTags()} also requires the experimental feature
   * enabled.
   *
   * @return the unmodifiable tag names
   */
  @Derived
  public Set<String> additionalTags() {
    Set<String> tags = configuredAdditionalTags();
    return tags != null ? tags : emptySet();
  }

  /**
   * Returns the maximum number of distinct values of an aggregated field per reporting interval,
   * read from {@code DD_TRACE_STATS_<FIELD>_CARDINALITY_LIMIT}. The key is read on each call.
   *
   * @param field the name of the field, such as {@code resource} or {@code http_endpoint}
   * @param defaultLimit the limit when the key is not set, or is not positive or above {@code
   *     65536}
   * @return the limit
   */
  public int cardinalityLimit(String field, int defaultLimit) {
    int limit = fieldCardinalityLimits().get(field, defaultLimit);
    if (limit <= 0) {
      log.debug(
          "Invalid trace.stats.{}.cardinality.limit={}; must be positive. Using default {}.",
          field,
          limit,
          defaultLimit);
      return defaultLimit;
    }
    if (limit > MAX_CARDINALITY_LIMIT) {
      log.warn(
          "trace.stats.{}.cardinality.limit={} exceeds the maximum of {}; using default {} to avoid excessive memory use.",
          field,
          limit,
          MAX_CARDINALITY_LIMIT,
          defaultLimit);
      return defaultLimit;
    }
    return limit;
  }

  static int defaultMaxAggregates() {
    return isTightHeap() ? 256 : 2048;
  }

  static int defaultMaxPending() {
    return isTightHeap() ? 64 : 128;
  }

  // The metrics inbox is an MpscArrayQueue<SpanSnapshot>; each saturated slot holds one
  // ~120 B SpanSnapshot. The historical default TRACER_METRICS_MAX_PENDING=2048 (logical) *
  // LEGACY_BATCH_SIZE=64 = 131072 slots was sized for the prior conflating-Batch model where
  // slot memory was only realized under burst; with one snapshot per slot, the worst-case
  // in-flight footprint is ~15 MB. At Xmx <= ~128 MB the G1 survivor region is too small to
  // absorb that footprint when the aggregator stalls -- observed catastrophically at Xmx64m
  // petclinic where SpanSnapshots overflow young gen and trigger To-space Exhausted -> Full
  // GC storms (0 r/s in the worst case).
  //
  // Cut the default accordingly:
  //   - normal heap: 128 logical * 64 = 8192 slots, ~1 MB worst-case in-flight. ~0.8 s of
  //     buffer at 10K spans/s, well above typical GC pause windows.
  //   - tight heap (Xmx < 128 MB): 64 logical * 64 = 4096 slots, ~500 KB worst case.
  //
  // Customers who explicitly configured TRACER_METRICS_MAX_PENDING keep their value (the
  // LEGACY_BATCH_SIZE multiplier still applies to it) -- only the implicit default shrinks.
  private static boolean isTightHeap() {
    return Runtime.getRuntime().maxMemory() < 128L * 1024 * 1024;
  }
}
