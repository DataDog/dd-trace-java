package datadog.trace.api.otlp;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.trace.api.otlp.OtlpSettings.nonNegative;
import static datadog.trace.api.otlp.OtlpSettings.positive;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.config.OtlpConfig.Compression;
import datadog.trace.api.config.OtlpConfig.Protocol;
import javax.annotation.Nullable;

/**
 * The OpenTelemetry logs settings: the activation, the exporter, the batch processor and the OTLP
 * export. The activation decides which instrumentations are applied, so it is build-time. The
 * OpenTelemetry settings reach these keys through the Datadog settings they map to.
 */
@ConfigGroup
public abstract class OtlpLogsConfig {
  /** The key of the OpenTelemetry logs settings, to load them from a config. */
  public static final ConfigGroupKey<OtlpLogsConfig> OTLP_LOGS_CONFIG_DESC =
      OtlpLogsConfigDescriptor.INSTANCE;

  private static final int DEFAULT_INTERVAL = 1_000;
  private static final int DEFAULT_TIMEOUT = 30_000;
  private static final int DEFAULT_QUEUE_SIZE = 2048;
  private static final int DEFAULT_BATCH_SIZE = 512;

  /**
   * Tells whether the OpenTelemetry logs are enabled, as set. {@link
   * datadog.trace.api.InstrumenterConfig#isLogsOtelEnabled()} also applies {@code
   * OTEL_SDK_DISABLED}.
   *
   * @return whether the OpenTelemetry logs are enabled, ignoring {@code OTEL_SDK_DISABLED}
   */
  // TODO(CFG-23) Apply OTEL_SDK_DISABLED here. ConfigProvider reads it from the OpenTelemetry
  //  system properties, environment variables and configuration file only, and ignores its empty
  //  values, which a key cannot express.
  @ConfigKey(value = "DD_LOGS_OTEL_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean configuredEnabled();

  /**
   * Returns the exporter of the OpenTelemetry logs.
   *
   * @return the exporter name, or {@code null} if unset
   */
  @ConfigKey("DD_LOGS_OTEL_EXPORTER")
  @Nullable
  public abstract String exporter();

  @ConfigKey("DD_LOGS_OTEL_INTERVAL")
  abstract int configuredInterval();

  @ConfigKey("DD_LOGS_OTEL_TIMEOUT")
  abstract int configuredTimeout();

  @ConfigKey("DD_LOGS_OTEL_QUEUE_SIZE")
  abstract int configuredQueueSize();

  @ConfigKey("DD_LOGS_OTEL_BATCH_SIZE")
  abstract int configuredBatchSize();

  /**
   * Returns the endpoint of the OTLP logs export, as set.
   *
   * @return the endpoint, or {@code null} for the default one on the agent host, that {@link
   *     datadog.trace.api.Config#getOtlpLogsEndpoint()} gives
   */
  // TODO(CFG-23) Default the endpoint here. Its default is on the agent host, which another group
  //  holds.
  @ConfigKey("DD_OTLP_LOGS_ENDPOINT")
  @Nullable
  public abstract String configuredEndpoint();

  /**
   * Returns the protocol of the OTLP logs export.
   *
   * @return the protocol
   */
  // TODO(CFG-5) Declare the HTTP/protobuf default in the registry, which declares none.
  @ConfigKey(value = "DD_OTLP_LOGS_PROTOCOL", defaultMethod = "defaultProtocol")
  public abstract Protocol protocol();

  /**
   * Returns the compression of the OTLP logs export.
   *
   * @return the compression
   */
  // TODO(CFG-5) Declare the no compression default in the registry, which declares none.
  @ConfigKey(value = "DD_OTLP_LOGS_COMPRESSION", defaultMethod = "defaultCompression")
  public abstract Compression compression();

  // TODO(CFG-3) Declare no default in the registry, as it does: the default is the export timeout,
  //  capped by its default. Until then, telemetry reports a null default.
  @ConfigKey("DD_OTLP_LOGS_TIMEOUT")
  @Nullable
  abstract Integer configuredOtlpTimeout();

  /**
   * Tells whether the OpenTelemetry logs are exported with OTLP.
   *
   * @return whether the exporter is {@code otlp}, ignoring case
   */
  @Derived
  public boolean otlpExporterEnabled() {
    return "otlp".equalsIgnoreCase(exporter());
  }

  /**
   * Returns the delay between two exports of the batch processor. A negative value reads as the
   * default.
   *
   * @return the delay, in milliseconds
   */
  @Derived
  public int interval() {
    return nonNegative("OTel logs interval", configuredInterval(), DEFAULT_INTERVAL);
  }

  /**
   * Returns the timeout of an export of the batch processor. A negative value reads as the default.
   *
   * @return the timeout, in milliseconds
   */
  @Derived
  public int timeout() {
    return nonNegative("OTel logs timeout", configuredTimeout(), DEFAULT_TIMEOUT);
  }

  /**
   * Returns the size of the queue of the batch processor. A value that is not positive reads as the
   * default.
   *
   * @return the number of log records
   */
  @Derived
  public int queueSize() {
    return positive("OTel logs queue size", configuredQueueSize(), DEFAULT_QUEUE_SIZE);
  }

  /**
   * Returns the size of a batch of the batch processor. A value that is not positive reads as the
   * default.
   *
   * @return the number of log records
   */
  @Derived
  public int batchSize() {
    return positive("OTel logs batch size", configuredBatchSize(), DEFAULT_BATCH_SIZE);
  }

  /**
   * Returns the timeout of the OTLP logs export. It defaults to the {@linkplain #timeout() export
   * timeout}, capped by its default, and a negative value reads as this default.
   *
   * @return the timeout, in milliseconds
   */
  @Derived
  public int otlpTimeout() {
    return OtlpSettings.otlpTimeout(
        "OTLP logs timeout", configuredOtlpTimeout(), timeout(), DEFAULT_TIMEOUT);
  }

  static Protocol defaultProtocol() {
    return Protocol.HTTP_PROTOBUF;
  }

  static Compression defaultCompression() {
    return Compression.NONE;
  }
}
