package datadog.trace.api.otlp;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.trace.api.otlp.OtlpSettings.nonNegative;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.config.OtlpConfig.Compression;
import datadog.trace.api.config.OtlpConfig.Protocol;
import javax.annotation.Nullable;

/**
 * The OpenTelemetry traces settings: the activation of the OpenTelemetry API support, the exporter
 * and the OTLP export. The activation decides which instrumentations are applied, so it is
 * build-time. The OpenTelemetry settings reach these keys through the Datadog settings they map to.
 */
@ConfigGroup
public abstract class OtlpTracesConfig {
  /** The key of the OpenTelemetry traces settings, to load them from a config. */
  public static final ConfigGroupKey<OtlpTracesConfig> OTLP_TRACES_CONFIG_DESC =
      OtlpTracesConfigDescriptor.INSTANCE;

  private static final int DEFAULT_OTLP_TIMEOUT = 10_000;

  /**
   * Tells whether the OpenTelemetry API support is enabled, as set. {@link
   * datadog.trace.api.InstrumenterConfig#isTraceOtelEnabled()} also applies {@code
   * OTEL_SDK_DISABLED}.
   *
   * @return whether the OpenTelemetry API support is enabled, ignoring {@code OTEL_SDK_DISABLED}
   */
  // TODO(CFG-23) Apply OTEL_SDK_DISABLED here. ConfigProvider reads it from the OpenTelemetry
  //  system properties, environment variables and configuration file only, and ignores its empty
  //  values, which a key cannot express.
  @ConfigKey(value = "DD_TRACE_OTEL_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean configuredEnabled();

  /**
   * Returns the exporter of the traces, as set. {@link
   * datadog.trace.api.Config#isTraceOtlpExporterEnabled()} also applies the OpenTelemetry semantics
   * switch, which forces the OTLP exporter.
   *
   * @return the exporter name, or {@code null} if unset
   */
  // TODO(CFG-23) Apply DD_TRACE_OTEL_SEMANTICS_ENABLED here once the tracing settings are ported.
  @ConfigKey("DD_TRACE_OTEL_EXPORTER")
  @Nullable
  public abstract String configuredExporter();

  /**
   * Returns the endpoint of the OTLP traces export, as set.
   *
   * @return the endpoint, or {@code null} for the default one on the agent host, that {@link
   *     datadog.trace.api.Config#getOtlpTracesEndpoint()} gives
   */
  // TODO(CFG-23) Default the endpoint here. Its default is on the agent host, which another group
  //  holds.
  @ConfigKey("DD_OTLP_TRACES_ENDPOINT")
  @Nullable
  public abstract String configuredEndpoint();

  /**
   * Returns the protocol of the OTLP traces export.
   *
   * @return the protocol
   */
  @ConfigKey("DD_OTLP_TRACES_PROTOCOL")
  public abstract Protocol protocol();

  /**
   * Returns the compression of the OTLP traces export.
   *
   * @return the compression
   */
  @ConfigKey("DD_OTLP_TRACES_COMPRESSION")
  public abstract Compression compression();

  @ConfigKey("DD_OTLP_TRACES_TIMEOUT")
  abstract int configuredOtlpTimeout();

  /**
   * Returns the timeout of the OTLP traces export. A negative value reads as the default.
   *
   * @return the timeout, in milliseconds
   */
  @Derived
  public int otlpTimeout() {
    return nonNegative("OTLP traces timeout", configuredOtlpTimeout(), DEFAULT_OTLP_TIMEOUT);
  }
}
