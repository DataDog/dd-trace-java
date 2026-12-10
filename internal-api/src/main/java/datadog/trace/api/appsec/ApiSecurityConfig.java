package datadog.trace.api.appsec;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import javax.annotation.Nullable;

/**
 * The API Security settings: the schema extraction and its sampling, the endpoint collection, and
 * the analysis of the downstream requests. The endpoint collection switch decides which
 * instrumentations are applied, so it is build-time.
 */
@ConfigGroup
public abstract class ApiSecurityConfig {
  /** The key of the API Security settings, to load them from a config. */
  public static final ConfigGroupKey<ApiSecurityConfig> API_SECURITY_CONFIG_DESC =
      ApiSecurityConfigDescriptor.INSTANCE;

  /**
   * Tells whether the API schemas are extracted while AppSec is active. {@code
   * DD_EXPERIMENTAL_API_SECURITY_ENABLED} is an alias of the key.
   *
   * @return whether API Security is enabled
   */
  @ConfigKey("DD_API_SECURITY_ENABLED")
  public abstract boolean enabled();

  /**
   * Returns the delay before the schemas of the same endpoint are extracted again.
   *
   * @return the delay, in seconds
   */
  @ConfigKey("DD_API_SECURITY_SAMPLE_DELAY")
  public abstract float sampleDelay();

  /**
   * Tells whether the endpoints of the application are collected and reported.
   *
   * @return whether the endpoint collection is enabled
   */
  @ConfigKey(value = "DD_API_SECURITY_ENDPOINT_COLLECTION_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean endpointCollectionEnabled();

  /**
   * Returns the largest number of endpoints reported in a telemetry message.
   *
   * @return the number of endpoints
   */
  @ConfigKey("DD_API_SECURITY_ENDPOINT_COLLECTION_MESSAGE_LIMIT")
  public abstract int endpointCollectionMessageLimit();

  /**
   * Returns the largest number of downstream requests whose body is analyzed per request.
   *
   * @return the number of downstream requests
   */
  @ConfigKey("DD_API_SECURITY_MAX_DOWNSTREAM_REQUEST_BODY_ANALYSIS")
  public abstract int maxDownstreamRequestBodyAnalysis();

  // TODO(CFG-5) Declare DD_API_SECURITY_DOWNSTREAM_REQUEST_BODY_ANALYSIS_SAMPLE_RATE and
  //  DD_API_SECURITY_DOWNSTREAM_REQUEST_ANALYSIS_SAMPLE_RATE as registry aliases of this key. Until
  //  then, it defaults to unset so that the request body key applies, and telemetry reports a null
  //  default for it.
  @ConfigKey(
      value = "DD_API_SECURITY_DOWNSTREAM_BODY_ANALYSIS_SAMPLE_RATE",
      defaultMethod = "unsetDouble")
  @Nullable
  abstract Double configuredBodyAnalysisSampleRate();

  @ConfigKey("DD_API_SECURITY_DOWNSTREAM_REQUEST_BODY_ANALYSIS_SAMPLE_RATE")
  abstract double configuredRequestBodyAnalysisSampleRate();

  /**
   * Returns the fraction of the downstream requests whose body is analyzed. {@code
   * DD_API_SECURITY_DOWNSTREAM_BODY_ANALYSIS_SAMPLE_RATE} wins over {@code
   * DD_API_SECURITY_DOWNSTREAM_REQUEST_BODY_ANALYSIS_SAMPLE_RATE}, whose alias is {@code
   * DD_API_SECURITY_DOWNSTREAM_REQUEST_ANALYSIS_SAMPLE_RATE}.
   *
   * @return the rate, as configured
   */
  @Derived
  public double downstreamRequestBodyAnalysisSampleRate() {
    Double rate = configuredBodyAnalysisSampleRate();
    return rate != null ? rate : configuredRequestBodyAnalysisSampleRate();
  }

  @Nullable
  static Double unsetDouble() {
    return null;
  }
}
