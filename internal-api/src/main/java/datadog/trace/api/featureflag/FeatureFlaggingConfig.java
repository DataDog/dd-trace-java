package datadog.trace.api.featureflag;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.internal.ValueParsing.parseEnum;
import static datadog.trace.api.FeatureFlaggingSource.AGENTLESS;
import static datadog.trace.api.FeatureFlaggingSource.INVALID;
import static datadog.trace.api.FeatureFlaggingSource.UNSET;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.FeatureFlaggingSource;
import javax.annotation.Nullable;

/**
 * The Feature Flags settings. The product switch and the configuration source decide whether the
 * Feature Flags integration is installed, so they are build-time. The other settings are the ones
 * the agent forwards to the {@code dd-openfeature} SDK.
 */
@ConfigGroup
public abstract class FeatureFlaggingConfig {
  /** The key of the Feature Flags settings, to load them from a config. */
  public static final ConfigGroupKey<FeatureFlaggingConfig> FEATURE_FLAGGING_CONFIG_DESC =
      FeatureFlaggingConfigDescriptor.INSTANCE;

  /**
   * Returns the product switch.
   *
   * @return whether Feature Flags is enabled
   */
  @ConfigKey(value = "DD_FEATURE_FLAGS_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean enabled();

  /**
   * Returns the configured source of the flag configuration, as set.
   *
   * @return the source
   */
  @ConfigKey(value = "DD_FEATURE_FLAGS_CONFIGURATION_SOURCE", lifecycle = BUILD_TIME)
  public abstract String configuredConfigurationSource();

  /**
   * Returns the base URL of the CDN that serves the flag configuration in agentless mode.
   *
   * @return the URL, or {@code null} for the Datadog one
   */
  @ConfigKey("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_BASE_URL")
  @Nullable
  public abstract String agentlessBaseUrl();

  /**
   * Returns the interval between two polls of the CDN in agentless mode.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_POLL_INTERVAL_SECONDS")
  public abstract int agentlessPollIntervalSeconds();

  /**
   * Returns the timeout of the CDN requests in agentless mode.
   *
   * @return the timeout, in seconds
   */
  @ConfigKey("DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_REQUEST_TIMEOUT_SECONDS")
  public abstract int agentlessRequestTimeoutSeconds();

  /**
   * Tells whether exposures are sent to Datadog. Exposure hooks receive them either way.
   *
   * @return whether exposures are sent
   */
  @ConfigKey("DD_FEATURE_FLAGS_EXPOSURES_DATADOG_LOGGING_ENABLED")
  public abstract boolean exposuresDatadogLoggingEnabled();

  /**
   * Tells whether an evaluation context attribute can opt subjects out of evaluation telemetry.
   *
   * @return whether the opt-out is enabled
   */
  @ConfigKey("DD_FEATURE_FLAGS_EVALUATION_TELEMETRY_PER_SUBJECT_OPT_OUT_ENABLED")
  public abstract boolean evaluationTelemetryPerSubjectOptOutEnabled();

  /**
   * Returns how an evaluation context attribute opts subjects out of experimentation.
   *
   * @return the mode
   */
  @ConfigKey("DD_FEATURE_FLAGS_EXPERIMENTATION_OPT_OUT_MODE")
  public abstract String experimentationOptOutMode();

  /**
   * Tells whether flag evaluations enrich the spans.
   *
   * @return whether span enrichment is enabled
   */
  @ConfigKey("DD_EXPERIMENTAL_FLAGGING_PROVIDER_SPAN_ENRICHMENT_ENABLED")
  public abstract boolean spanEnrichmentEnabled();

  /**
   * Tells whether flag evaluation counts are sent.
   *
   * @return whether evaluation counts are sent
   */
  @ConfigKey("DD_FLAGGING_EVALUATION_COUNTS_ENABLED")
  public abstract boolean evaluationCountsEnabled();

  /**
   * Returns the source of the flag configuration that {@code DD_FEATURE_FLAGS_CONFIGURATION_SOURCE}
   * selects. Its value is case insensitive but not trimmed.
   *
   * @return {@link FeatureFlaggingSource#AGENTLESS} if the source is blank, {@link
   *     FeatureFlaggingSource#INVALID} if it is not supported, else the source
   */
  @Derived
  public FeatureFlaggingSource configurationSource() {
    String value = configuredConfigurationSource();
    if (value.trim().isEmpty()) {
      return AGENTLESS;
    }
    FeatureFlaggingSource source;
    try {
      source = parseEnum(FeatureFlaggingSource.class, value);
    } catch (IllegalArgumentException e) {
      return INVALID;
    }
    return source == UNSET ? INVALID : source;
  }
}
