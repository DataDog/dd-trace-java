package datadog.trace.api.otlp;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.trace.api.otlp.OtlpSettings.nonNegative;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.config.OtlpConfig.Compression;
import datadog.trace.api.config.OtlpConfig.Protocol;
import datadog.trace.api.config.OtlpConfig.Temporality;
import javax.annotation.Nullable;

/**
 * The OpenTelemetry metrics settings: the activation, the exporter, the export interval, the
 * cardinality limit, the experimental and self-monitoring metrics, and the OTLP export. The
 * activation decides which instrumentations are applied, so it is build-time. The OpenTelemetry
 * settings reach these keys through the Datadog settings they map to.
 */
@ConfigGroup
public abstract class OtlpMetricsConfig {
  /** The key of the OpenTelemetry metrics settings, to load them from a config. */
  public static final ConfigGroupKey<OtlpMetricsConfig> OTLP_METRICS_CONFIG_DESC =
      OtlpMetricsConfigDescriptor.INSTANCE;

  // Defaults recommended by Datadog, which differ from the OpenTelemetry ones (60s and 30s)
  private static final int DEFAULT_INTERVAL = 10_000;
  private static final int DEFAULT_TIMEOUT = 7_500;
  private static final int DEFAULT_CARDINALITY_LIMIT = 2_000;

  /**
   * Tells whether the OpenTelemetry metrics are enabled, as set. {@link
   * datadog.trace.api.InstrumenterConfig#isMetricsOtelEnabled()} also applies {@code
   * OTEL_SDK_DISABLED}.
   *
   * @return whether the OpenTelemetry metrics are enabled, ignoring {@code OTEL_SDK_DISABLED}
   */
  // TODO(CFG-23) Apply OTEL_SDK_DISABLED here. ConfigProvider reads it from the OpenTelemetry
  //  system properties, environment variables and configuration file only, and ignores its empty
  //  values, which a key cannot express.
  @ConfigKey(value = "DD_METRICS_OTEL_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean configuredEnabled();

  /**
   * Returns the exporter of the OpenTelemetry metrics.
   *
   * @return the exporter name, or {@code null} if unset
   */
  @ConfigKey("DD_METRICS_OTEL_EXPORTER")
  @Nullable
  public abstract String exporter();

  @ConfigKey("DD_METRICS_OTEL_INTERVAL")
  abstract int configuredInterval();

  @ConfigKey("DD_METRICS_OTEL_TIMEOUT")
  abstract int configuredTimeout();

  @ConfigKey("DD_METRICS_OTEL_CARDINALITY_LIMIT")
  abstract int configuredCardinalityLimit();

  /**
   * Tells whether the experimental OpenTelemetry runtime metrics are emitted.
   *
   * @return whether the experimental metrics are enabled
   */
  @ConfigKey("DD_METRICS_OTEL_EXPERIMENTAL_ENABLED")
  public abstract boolean experimentalEnabled();

  /**
   * Tells whether the OpenTelemetry SDK self-monitoring metrics ({@code otel.sdk.*}) are opted in.
   * {@link datadog.trace.api.Config#isOtelSdkSelfMonitoringMetricsActive()} tells whether they are
   * emitted.
   *
   * @return whether the self-monitoring metrics are opted in
   */
  @ConfigKey("DD_TRACE_OTEL_SDK_SELF_MONITORING_METRICS_ENABLED")
  public abstract boolean sdkSelfMonitoringEnabled();

  /**
   * Returns the endpoint of the OTLP metrics export, as set.
   *
   * @return the endpoint, or {@code null} for the default one on the agent host, that {@link
   *     datadog.trace.api.Config#getOtlpMetricsEndpoint()} gives
   */
  // TODO(CFG-23) Default the endpoint here. Its default is on the agent host, which another group
  //  holds.
  @ConfigKey("DD_OTLP_METRICS_ENDPOINT")
  @Nullable
  public abstract String configuredEndpoint();

  /**
   * Returns the protocol of the OTLP metrics export.
   *
   * @return the protocol
   */
  @ConfigKey("DD_OTLP_METRICS_PROTOCOL")
  public abstract Protocol protocol();

  /**
   * Returns the compression of the OTLP metrics export.
   *
   * @return the compression
   */
  @ConfigKey("DD_OTLP_METRICS_COMPRESSION")
  public abstract Compression compression();

  // TODO(CFG-3) Declare no default in the registry: the default is the export timeout, capped by
  //  its default. Until then, the key defaults to unset and telemetry reports a null default.
  @ConfigKey(value = "DD_OTLP_METRICS_TIMEOUT", defaultMethod = "unsetInteger")
  @Nullable
  abstract Integer configuredOtlpTimeout();

  /**
   * Returns the aggregation temporality the OTLP metrics export prefers.
   *
   * @return the temporality
   */
  @ConfigKey("DD_OTLP_METRICS_TEMPORALITY_PREFERENCE")
  public abstract Temporality temporalityPreference();

  /**
   * Tells whether the OpenTelemetry metrics are exported with OTLP.
   *
   * @return whether the exporter is {@code otlp}, ignoring case
   */
  @Derived
  public boolean otlpExporterEnabled() {
    return "otlp".equalsIgnoreCase(exporter());
  }

  /**
   * Returns the interval between two exports. A negative value reads as the default.
   *
   * @return the interval, in milliseconds
   */
  @Derived
  public int interval() {
    return nonNegative("OTel metrics interval", configuredInterval(), DEFAULT_INTERVAL);
  }

  /**
   * Returns the timeout of an export. A negative value reads as the default.
   *
   * @return the timeout, in milliseconds
   */
  @Derived
  public int timeout() {
    return nonNegative("OTel metrics timeout", configuredTimeout(), DEFAULT_TIMEOUT);
  }

  /**
   * Returns the largest number of points of a metric. A negative value reads as the default.
   *
   * @return the number of points
   */
  @Derived
  public int cardinalityLimit() {
    return nonNegative(
        "OTel metrics cardinality limit", configuredCardinalityLimit(), DEFAULT_CARDINALITY_LIMIT);
  }

  /**
   * Returns the timeout of the OTLP metrics export. It defaults to the {@linkplain #timeout()
   * export timeout}, capped by its default, and a negative value reads as this default.
   *
   * @return the timeout, in milliseconds
   */
  @Derived
  public int otlpTimeout() {
    return OtlpSettings.otlpTimeout(
        "OTLP metrics timeout", configuredOtlpTimeout(), timeout(), DEFAULT_TIMEOUT);
  }

  @Nullable
  static Integer unsetInteger() {
    return null;
  }
}
