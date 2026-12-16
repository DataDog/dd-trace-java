package datadog.trace.api.profiling;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Resolution.MERGE;
import static datadog.trace.api.profiling.ProfilingEnablement.AUTO;
import static java.util.Collections.emptyMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.environment.SystemProperties;
import java.util.Map;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The profiler settings shared by its engines: the activation, the start, the uploads and the
 * sampling of the instrumentation-based events. The activation and the direct allocation switch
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
}
