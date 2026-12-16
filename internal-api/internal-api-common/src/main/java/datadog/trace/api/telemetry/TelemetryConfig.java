package datadog.trace.api.telemetry;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The instrumentation telemetry settings: the activation, the intervals of the heartbeats and
 * metrics, and the collection of metrics, logs and dependencies. The activation decides whether the
 * telemetry instrumentations are installed, so it is build-time.
 */
@ConfigGroup
public abstract class TelemetryConfig {
  /** The key of the telemetry settings, to load them from a config. */
  public static final ConfigGroupKey<TelemetryConfig> TELEMETRY_CONFIG_DESC =
      TelemetryConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(TelemetryConfig.class);
  private static final float DEFAULT_HEARTBEAT_INTERVAL = 60;
  private static final float DEFAULT_METRICS_INTERVAL = 10;

  /**
   * Returns the product switch, as set. {@link datadog.trace.api.InstrumenterConfig} disables
   * telemetry in native images whatever this setting.
   *
   * @return whether telemetry is enabled
   */
  @ConfigKey(value = "DD_INSTRUMENTATION_TELEMETRY_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean enabled();

  @ConfigKey("DD_TELEMETRY_HEARTBEAT_INTERVAL")
  abstract float configuredHeartbeatInterval();

  /**
   * Returns the interval of the extended heartbeats.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_TELEMETRY_EXTENDED_HEARTBEAT_INTERVAL")
  public abstract long extendedHeartbeatInterval();

  @ConfigKey("DD_TELEMETRY_METRICS_INTERVAL")
  abstract float configuredMetricsInterval();

  /**
   * Tells whether the telemetry metrics are collected and sent.
   *
   * @return whether the metrics are enabled
   */
  @ConfigKey("DD_TELEMETRY_METRICS_ENABLED")
  public abstract boolean metricsEnabled();

  /**
   * Tells whether the logs of the tracer are collected and sent, as set. {@link
   * datadog.trace.api.Config#isTelemetryLogCollectionEnabled()} also requires telemetry enabled.
   *
   * @return whether the log collection is enabled
   */
  @ConfigKey("DD_TELEMETRY_LOG_COLLECTION_ENABLED")
  public abstract boolean logCollectionEnabled();

  /**
   * Tells whether the dependencies of the application are collected and sent.
   *
   * @return whether the dependency collection is enabled
   */
  @ConfigKey("DD_TELEMETRY_DEPENDENCY_COLLECTION_ENABLED")
  public abstract boolean dependencyCollectionEnabled();

  /**
   * Returns the maximum number of distinct dependency locations queued for resolution.
   *
   * @return the queue size
   */
  @ConfigKey("DD_TELEMETRY_DEPENDENCY_RESOLUTION_QUEUE_SIZE")
  public abstract int dependencyResolutionQueueSize();

  /**
   * Returns the period of the resolution of the queued dependencies.
   *
   * @return the period, in milliseconds
   */
  @ConfigKey("DD_TELEMETRY_DEPENDENCY_RESOLUTION_PERIOD_MILLIS")
  public abstract long dependencyResolutionPeriodMillis();

  /**
   * Tells whether the telemetry requests are flagged as debug requests.
   *
   * @return whether the debug requests are enabled
   */
  @ConfigKey("DD_TELEMETRY_DEBUG_REQUESTS_ENABLED")
  public abstract boolean debugRequestsEnabled();

  /**
   * Returns the interval of the heartbeats.
   *
   * @return the configured interval, in seconds, or {@code 60} if it is outside {@code [0.1, 3600]}
   */
  @Derived
  public float heartbeatInterval() {
    return validInterval("heartbeat", configuredHeartbeatInterval(), DEFAULT_HEARTBEAT_INTERVAL);
  }

  /**
   * Returns the interval of the metrics collection.
   *
   * @return the configured interval, in seconds, or {@code 10} if it is outside {@code [0.1, 3600]}
   */
  @Derived
  public float metricsInterval() {
    return validInterval("metrics", configuredMetricsInterval(), DEFAULT_METRICS_INTERVAL);
  }

  private static float validInterval(String name, float interval, float defaultInterval) {
    if (interval < 0.1 || interval > 3600) {
      log.warn(
          "Invalid Telemetry {} interval: {}. The value must be in range 0.1-3600", name, interval);
      return defaultInterval;
    }
    return interval;
  }
}
