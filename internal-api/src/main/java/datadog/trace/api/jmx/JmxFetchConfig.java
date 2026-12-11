package datadog.trace.api.jmx;

import static datadog.config.Resolution.MERGE;
import static datadog.config.internal.ValueParsing.parseList;
import static java.util.Collections.emptyMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The JMXFetch settings: the collector switch and start delay, the metric configurations, the
 * collection periods, the tags of the JMX metrics and the collection of the services of the traces.
 */
@ConfigGroup
public abstract class JmxFetchConfig {
  /** The key of the JMXFetch settings, to load them from a config. */
  public static final ConfigGroupKey<JmxFetchConfig> JMX_FETCH_CONFIG_DESC =
      JmxFetchConfigDescriptor.INSTANCE;

  @ConfigKey(value = "DD_TRACE_JMX_TAGS", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredTags();

  /**
   * Returns the JMXFetch switch. JMXFetch also needs the runtime metrics to be enabled.
   *
   * @return whether JMXFetch is enabled
   */
  @ConfigKey("DD_JMXFETCH_ENABLED")
  public abstract boolean enabled();

  /**
   * Returns the delay before the agent starts JMX, and with it JMXFetch, and connects to DogStatsD.
   * {@code DD_JMXFETCH_START_DELAY} is an alias of the key.
   *
   * @return the delay, in seconds
   */
  @ConfigKey("DD_DOGSTATSD_START_DELAY")
  public abstract int startDelay();

  /**
   * Returns the directory of the JMXFetch check configurations.
   *
   * @return the directory, or {@code null} for none
   */
  @ConfigKey("DD_JMXFETCH_CONFIG_DIR")
  @Nullable
  public abstract String configDir();

  // TODO(CFG-2) Bind the lists below as List<String> and drop the derived values once the
  //  configuration registry declares them as arrays instead of strings.
  @ConfigKey("DD_JMXFETCH_CONFIG")
  @Nullable
  abstract String configuredConfigs();

  @ConfigKey("DD_JMXFETCH_METRICS_CONFIGS")
  @Nullable
  abstract String configuredMetricsConfigs();

  /**
   * Returns the period between two JMXFetch checks.
   *
   * @return the period, in milliseconds, or {@code null} for the JMXFetch default
   */
  @ConfigKey("DD_JMXFETCH_CHECK_PERIOD")
  @Nullable
  public abstract Integer checkPeriod();

  /**
   * Returns the period of the first refreshes of the MBeans list.
   *
   * @return the period, in seconds, or {@code null} for the JMXFetch default
   */
  @ConfigKey("DD_JMXFETCH_INITIAL_REFRESH_BEANS_PERIOD")
  @Nullable
  public abstract Integer initialRefreshBeansPeriod();

  /**
   * Returns the period between two refreshes of the MBeans list.
   *
   * @return the period, in seconds, or {@code null} for the JMXFetch default
   */
  @ConfigKey("DD_JMXFETCH_REFRESH_BEANS_PERIOD")
  @Nullable
  public abstract Integer refreshBeansPeriod();

  /**
   * Tells whether JMXFetch reports the runtime metrics for each service of the traces.
   *
   * @return whether the services of the traces are collected
   */
  @ConfigKey("DD_JMXFETCH_MULTIPLE_RUNTIME_SERVICES_ENABLED")
  public abstract boolean multipleRuntimeServicesEnabled();

  /**
   * Returns the largest number of services JMXFetch reports the runtime metrics for.
   *
   * @return the number of services
   */
  @ConfigKey("DD_JMXFETCH_MULTIPLE_RUNTIME_SERVICES_LIMIT")
  public abstract int multipleRuntimeServicesLimit();

  /**
   * Returns the tags of the JMX metrics, merged from every source.
   *
   * @return the unmodifiable tags
   */
  @Derived
  public Map<String, String> tags() {
    Map<String, String> tags = configuredTags();
    return tags != null ? tags : emptyMap();
  }

  /**
   * Returns the files of the JMXFetch check configurations.
   *
   * @return the unmodifiable file names, none if unset
   */
  @Derived
  public List<String> configs() {
    return parseList(configuredConfigs(), ',');
  }

  /**
   * Returns the files of the JMXFetch metric configurations, from the deprecated {@code
   * DD_JMXFETCH_METRICS_CONFIGS} key.
   *
   * @return the unmodifiable file names, none if unset
   */
  @Derived
  public List<String> metricsConfigs() {
    return parseList(configuredMetricsConfigs(), ',');
  }
}
