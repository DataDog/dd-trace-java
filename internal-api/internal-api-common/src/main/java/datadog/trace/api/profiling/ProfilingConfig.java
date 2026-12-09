package datadog.trace.api.profiling;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Resolution.MERGE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_PROCESS_CONTEXT_ENABLED_DEFAULT;
import static datadog.trace.api.profiling.ProfilingEnablement.AUTO;
import static datadog.trace.util.CollectionUtils.tryMakeImmutableList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableSet;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.environment.SystemProperties;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The profiler settings shared by its engines: the activation, the start, the uploads and the
 * sampling of the instrumentation-based events, the recorded features and the processing of the
 * recordings. The activation, the direct allocation, queueing time and ultra minimal switches
 * decide which instrumentations are applied, so they are build-time.
 */
@ConfigGroup
public abstract class ProfilingConfig {
  /** The key of the profiler settings, to load them from a config. */
  public static final ConfigGroupKey<ProfilingConfig> PROFILING_CONFIG_DESC =
      ProfilingConfigDescriptor.INSTANCE;

  /** The start delay of an automatic activation, whatever the configured one. */
  static final int AUTO_START_DELAY = 10;

  private static final Logger log = LoggerFactory.getLogger(ProfilingConfig.class);

  /**
   * Returns the activation, as set.
   *
   * @return the activation, such as {@code true}, {@code auto} or {@code armed}
   */
  @ConfigKey(value = "DD_PROFILING_ENABLED", lifecycle = BUILD_TIME)
  public abstract String configuredEnabled();

  /**
   * Tells whether the direct allocation profiling instrumentations are applied.
   *
   * @return whether direct allocation profiling is enabled
   */
  @ConfigKey(value = "DD_PROFILING_DIRECTALLOCATION_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean directAllocationEnabled();

  /**
   * Tells whether profiles go directly to the Datadog intake rather than through the Agent.
   *
   * @return whether profiling is agentless
   */
  @ConfigKey("DD_PROFILING_AGENTLESS")
  public abstract boolean agentless();

  /**
   * Returns the URL the profiles are sent to, whatever the agentless setting.
   *
   * @return the URL, or {@code null} for the Agent or intake one
   */
  @ConfigKey("DD_PROFILING_URL")
  @Nullable
  public abstract String url();

  @ConfigKey(value = "DD_PROFILING_TAGS", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredTags();

  @ConfigKey("DD_PROFILING_START_DELAY")
  abstract int configuredStartDelay();

  /**
   * Tells whether the profiler is requested to start in premain, as set, whatever the activation.
   *
   * @return whether the start is forced first
   */
  @ConfigKey("DD_PROFILING_START_FORCE_FIRST")
  public abstract boolean configuredStartForceFirst();

  /**
   * Returns the period between two uploads, which is also the duration of a recording.
   *
   * @return the period, in seconds
   */
  @ConfigKey("DD_PROFILING_UPLOAD_PERIOD")
  public abstract int uploadPeriod();

  /**
   * Returns the file of JFR settings that override the default ones.
   *
   * @return the file path, or {@code null} for none
   */
  @ConfigKey("DD_PROFILING_JFR_TEMPLATE_OVERRIDE_FILE")
  @Nullable
  public abstract String templateOverrideFile();

  /**
   * Returns the timeout of the profile uploads.
   *
   * @return the timeout, in seconds
   */
  @ConfigKey("DD_PROFILING_UPLOAD_TIMEOUT")
  public abstract int uploadTimeout();

  /**
   * Returns the compression of the uploaded profiles.
   *
   * @return the compression, such as {@code zstd}, {@code lz4} or {@code off}
   */
  @ConfigKey("DD_PROFILING_DEBUG_UPLOAD_COMPRESSION")
  public abstract String uploadCompression();

  /**
   * Returns the host of the proxy for the profile uploads.
   *
   * @return the host, or {@code null} for no proxy
   */
  @ConfigKey("DD_PROFILING_PROXY_HOST")
  @Nullable
  public abstract String proxyHost();

  /**
   * Returns the port of the proxy for the profile uploads.
   *
   * @return the port
   */
  @ConfigKey("DD_PROFILING_PROXY_PORT")
  public abstract int proxyPort();

  /**
   * Returns the user name of the proxy for the profile uploads.
   *
   * @return the user name, or {@code null} for none
   */
  @ConfigKey("DD_PROFILING_PROXY_USERNAME")
  @Nullable
  public abstract String proxyUsername();

  /**
   * Returns the password of the proxy for the profile uploads.
   *
   * @return the password, or {@code null} for none
   */
  @ConfigKey("DD_PROFILING_PROXY_PASSWORD")
  @Nullable
  public abstract String proxyPassword();

  /**
   * Returns the number of exception samples per recording, which also limits the backpressure
   * samples.
   *
   * @return the limit
   */
  @ConfigKey("DD_PROFILING_EXCEPTION_SAMPLE_LIMIT")
  public abstract int exceptionSampleLimit();

  /**
   * Tells whether rejected executions are sampled. A build-time key: executor rejection advice
   * reads it, which can run in the native image builder.
   *
   * @return whether backpressure sampling is enabled
   */
  @ConfigKey(value = "DD_PROFILING_BACKPRESSURE_SAMPLING_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean backpressureSamplingEnabled();

  /**
   * Returns the number of direct allocation samples per recording.
   *
   * @return the limit
   */
  @ConfigKey("DD_PROFILING_DIRECT_ALLOCATION_SAMPLE_LIMIT")
  public abstract int directAllocationSampleLimit();

  /**
   * Returns the number of exception types the exception histogram reports.
   *
   * @return the number of types
   */
  @ConfigKey("DD_PROFILING_EXCEPTION_HISTOGRAM_TOP_ITEMS")
  public abstract int exceptionHistogramTopItems();

  /**
   * Returns the number of exception types the exception histogram counts.
   *
   * @return the number of types
   */
  @ConfigKey("DD_PROFILING_EXCEPTION_HISTOGRAM_MAX_COLLECTION_SIZE")
  public abstract int exceptionHistogramMaxCollectionSize();

  /**
   * Tells whether the exceptions thrown by agent threads are ignored.
   *
   * @return whether agent threads are excluded
   */
  @ConfigKey("DD_PROFILING_EXCLUDE_AGENT_THREADS")
  public abstract boolean excludeAgentThreads();

  /**
   * Tells whether exception samples record the exception message.
   *
   * @return whether the message is recorded
   */
  @ConfigKey("DD_PROFILING_EXCEPTION_RECORD_MESSAGE")
  public abstract boolean exceptionRecordMessage();

  /**
   * Tells whether a profile too large for the intake is replaced by a summary.
   *
   * @return whether the summary is sent
   */
  @ConfigKey("DD_PROFILING_UPLOAD_SUMMARY_ON_413")
  public abstract boolean uploadSummaryOn413Enabled();

  /**
   * Tells whether the profiler records timeline events.
   *
   * @return whether timeline events are enabled
   */
  @ConfigKey("DD_PROFILING_TIMELINE_EVENTS_ENABLED")
  public abstract boolean timelineEventsEnabled();

  /**
   * Returns the base directory of the profiler temporary files.
   *
   * @return the directory
   */
  // TODO(CFG-3) Declare no default in the registry: the default is the JVM temporary directory
  @ConfigKey(value = "DD_PROFILING_TEMPDIR", defaultMethod = "defaultTempDir")
  public abstract String tempDir();

  /**
   * Tells whether the profiler records the fewest events, which also disables its instrumentations.
   *
   * @return whether the ultra minimal mode is enabled
   */
  @ConfigKey(value = "DD_PROFILING_ULTRA_MINIMAL", lifecycle = BUILD_TIME)
  public abstract boolean ultraMinimal();

  // TODO(CFG-3) Declare no default in the registry: the profiler engines compute it from the JVM
  @ConfigKey(value = "DD_PROFILING_HEAP_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean configuredHeapEnabled();

  // TODO(CFG-3) Declare no default in the registry: the profiler engines compute it from the JVM
  @ConfigKey(value = "DD_PROFILING_ALLOCATION_ENABLED", defaultMethod = "unsetBoolean")
  @Nullable
  abstract Boolean configuredAllocationEnabled();

  /**
   * Tells whether the profiler records the endpoints of the traces.
   *
   * @return whether endpoint collection is enabled
   */
  @ConfigKey("DD_PROFILING_ENDPOINT_COLLECTION_ENABLED")
  public abstract boolean endpointCollectionEnabled();

  /**
   * Tells whether the profiler records the time tasks spend queued. A build-time key: it decides
   * which executor instrumentations are applied.
   *
   * @return whether queueing time profiling is enabled
   */
  @ConfigKey(value = "DD_PROFILING_QUEUEING_TIME_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean queueingTimeEnabled();

  /**
   * Returns the shortest queueing time that the profiler records.
   *
   * @return the threshold, in milliseconds
   */
  @ConfigKey("DD_PROFILING_QUEUEING_TIME_THRESHOLD_MILLIS")
  public abstract long queueingTimeThresholdMillis();

  // TODO(CFG-2) Bind the lists below as List<String> and drop items() once the configuration
  // registry declares them as arrays instead of strings.
  @ConfigKey("DD_PROFILING_CONTEXT_ATTRIBUTES")
  @Nullable
  abstract String configuredContextAttributes();

  @ConfigKey("DD_PROFILING_SCRUB_EXCLUDE_EVENTS")
  @Nullable
  abstract String configuredScrubExcludeEvents();

  /**
   * Tells whether the span name is a context attribute of the samples.
   *
   * @return whether the span name attribute is enabled
   */
  @ConfigKey("DD_PROFILING_CONTEXT_ATTRIBUTES_SPAN_NAME_ENABLED")
  public abstract boolean spanNameContextAttributeEnabled();

  /**
   * Tells whether the resource name is a context attribute of the samples.
   *
   * @return whether the resource name attribute is enabled
   */
  @ConfigKey("DD_PROFILING_CONTEXT_ATTRIBUTES_RESOURCE_NAME_ENABLED")
  public abstract boolean resourceNameContextAttributeEnabled();

  /**
   * Tells whether the profiler logs the details of its operations at debug level.
   *
   * @return whether detailed debug logging is enabled
   */
  @ConfigKey("DD_PROFILING_DETAILED_DEBUG_LOGGING")
  public abstract boolean detailedDebugLogging();

  /**
   * Tells whether the profiler records the code hotspots of the traces.
   *
   * @return whether code hotspots are enabled
   */
  @ConfigKey("DD_PROFILING_HOTSPOTS_ENABLED")
  public abstract boolean hotspotsEnabled();

  // TODO(CFG-3) Declare no default in the registry: it follows the Datadog profiler activation
  @ConfigKey(value = "DD_PROFILING_AUXILIARY", defaultMethod = "unsetString")
  @Nullable
  abstract String configuredAuxiliaryType();

  /**
   * Tells whether the recordings are scrubbed of sensitive values before they are sent.
   *
   * @return whether scrubbing is enabled
   */
  @ConfigKey("DD_PROFILING_SCRUB_ENABLED")
  public abstract boolean scrubEnabled();

  /**
   * Tells whether a recording that cannot be scrubbed is sent as it is rather than dropped.
   *
   * @return whether scrubbing fails open
   */
  @ConfigKey("DD_PROFILING_SCRUB_FAIL_OPEN")
  public abstract boolean scrubFailOpen();

  /**
   * Returns the directory where a copy of each recording is written, for debugging.
   *
   * @return the directory, or {@code null} for none
   */
  @ConfigKey("DD_PROFILING_DEBUG_DUMP_PATH")
  @Nullable
  public abstract String debugDumpPath();

  /**
   * Tells whether the process context is published for the OpenTelemetry profilers.
   *
   * @return whether the process context is enabled
   */
  // TODO(CFG-5) Declare the true default of the profiler in the registry
  @ConfigKey(
      value = "DD_PROFILING_EXPERIMENTAL_PROCESS_CONTEXT_ENABLED",
      defaultMethod = "defaultProcessContextEnabled")
  public abstract boolean processContextEnabled();

  /**
   * Tells whether live heap profiling is enabled.
   *
   * @param enabledByDefault whether it is enabled when not set
   * @return whether live heap profiling is enabled
   */
  public boolean heapEnabled(boolean enabledByDefault) {
    Boolean enabled = configuredHeapEnabled();
    return enabled != null ? enabled : enabledByDefault;
  }

  /**
   * Tells whether allocation profiling is enabled.
   *
   * @param enabledByDefault whether it is enabled when not set
   * @return whether allocation profiling is enabled
   */
  public boolean allocationEnabled(boolean enabledByDefault) {
    Boolean enabled = configuredAllocationEnabled();
    return enabled != null ? enabled : enabledByDefault;
  }

  /**
   * Returns the auxiliary profiler.
   *
   * @param defaultType the auxiliary profiler when not set
   * @return the auxiliary profiler, such as {@code ddprof} or {@code none}
   */
  public String auxiliaryType(String defaultType) {
    String type = configuredAuxiliaryType();
    return type != null ? type : defaultType;
  }

  /**
   * Returns the context attributes of the samples, besides the span and resource names.
   *
   * @return the unmodifiable attribute names
   */
  @Derived
  public Set<String> contextAttributes() {
    return unmodifiableSet(new HashSet<>(items(configuredContextAttributes())));
  }

  /**
   * Returns the event types that scrubbing leaves as they are.
   *
   * @return the unmodifiable event type names
   */
  @Derived
  public List<String> scrubExcludeEvents() {
    return items(configuredScrubExcludeEvents());
  }

  /**
   * Returns the activation.
   *
   * @return the activation, {@link ProfilingEnablement#DISABLED} if the value is not supported
   */
  @Derived
  public ProfilingEnablement enablement() {
    return ProfilingEnablement.of(configuredEnabled());
  }

  /**
   * Returns the tags of the profiles, merged from every source.
   *
   * @return the unmodifiable tags
   */
  @Derived
  public Map<String, String> tags() {
    Map<String, String> tags = configuredTags();
    return tags != null ? tags : emptyMap();
  }

  /**
   * Returns the delay before the profiler starts. An automatic activation always uses the default
   * delay.
   *
   * @return the delay, in seconds
   */
  @Derived
  public int startDelay() {
    int startDelay = configuredStartDelay();
    if (isAutomatic() && startDelay != AUTO_START_DELAY) {
      log.warn(
          "Profiling start delay is set to {}s, but profiling enablement is set to auto. Using the default delay of {}s.",
          startDelay,
          AUTO_START_DELAY);
      return AUTO_START_DELAY;
    }
    return startDelay;
  }

  /**
   * Tells whether the profiler starts in premain. An automatic activation never does.
   *
   * @return whether the start is forced first
   */
  @Derived
  public boolean startForceFirst() {
    boolean startForceFirst = configuredStartForceFirst();
    if (isAutomatic() && startForceFirst) {
      log.warn(
          "Profiling is requested to start immediately, but profiling enablement is set to auto. Profiling will be started with delay of {}s.",
          AUTO_START_DELAY);
      return false;
    }
    return startForceFirst;
  }

  private boolean isAutomatic() {
    return enablement() == AUTO;
  }

  static String defaultTempDir() {
    return SystemProperties.get("java.io.tmpdir");
  }

  static boolean defaultProcessContextEnabled() {
    return PROFILING_PROCESS_CONTEXT_ENABLED_DEFAULT;
  }

  @Nullable
  static Boolean unsetBoolean() {
    return null;
  }

  @Nullable
  static String unsetString() {
    return null;
  }

  /**
   * Splits a comma-separated list, trimming each item and keeping empty ones.
   *
   * @param value the list, or {@code null}
   * @return the unmodifiable items, none if the list is blank
   */
  @SuppressForbidden // split on single-character uses a fast path
  static List<String> items(@Nullable String value) {
    String trimmed = value == null ? "" : value.trim();
    if (trimmed.isEmpty()) {
      return emptyList();
    }
    String[] parts = trimmed.split(",", -1);
    List<String> items = new ArrayList<>(parts.length);
    for (String part : parts) {
      items.add(part.trim());
    }
    return tryMakeImmutableList(items);
  }
}
