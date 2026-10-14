package datadog.trace.api.config;

public final class OtlpConfig {

  public static final String LOGS_OTEL_ENABLED = "logs.otel.enabled";
  public static final String LOGS_OTEL_EXPORTER = "logs.otel.exporter";
  public static final String LOGS_OTEL_INTERVAL = "logs.otel.interval";
  public static final String LOGS_OTEL_TIMEOUT = "logs.otel.timeout";
  public static final String LOGS_OTEL_QUEUE_SIZE = "logs.otel.queue.size";
  public static final String LOGS_OTEL_BATCH_SIZE = "logs.otel.batch.size";

  public static final String OTLP_LOGS_ENDPOINT = "otlp.logs.endpoint";
  public static final String OTLP_LOGS_HEADERS = "otlp.logs.headers";
  public static final String OTLP_LOGS_PROTOCOL = "otlp.logs.protocol";
  public static final String OTLP_LOGS_COMPRESSION = "otlp.logs.compression";
  public static final String OTLP_LOGS_TIMEOUT = "otlp.logs.timeout";

  public static final String METRICS_OTEL_ENABLED = "metrics.otel.enabled";
  public static final String METRICS_OTEL_EXPORTER = "metrics.otel.exporter";
  public static final String METRICS_OTEL_INTERVAL = "metrics.otel.interval";
  public static final String METRICS_OTEL_TIMEOUT = "metrics.otel.timeout";
  public static final String METRICS_OTEL_CARDINALITY_LIMIT = "metrics.otel.cardinality.limit";
  public static final String METRICS_OTEL_EXPERIMENTAL_ENABLED =
      "metrics.otel.experimental.enabled";
  // OTel SDK self-monitoring metrics (otel.sdk.*), emitted through the OTLP metrics pipeline
  public static final String TRACE_OTEL_SDK_SELF_MONITORING_METRICS_ENABLED =
      "trace.otel.sdk.self.monitoring.metrics.enabled";

  public static final String OTLP_METRICS_ENDPOINT = "otlp.metrics.endpoint";
  public static final String OTLP_METRICS_HEADERS = "otlp.metrics.headers";
  public static final String OTLP_METRICS_PROTOCOL = "otlp.metrics.protocol";
  public static final String OTLP_METRICS_COMPRESSION = "otlp.metrics.compression";
  public static final String OTLP_METRICS_TIMEOUT = "otlp.metrics.timeout";
  public static final String OTLP_METRICS_TEMPORALITY_PREFERENCE =
      "otlp.metrics.temporality.preference";

  public static final String OTEL_TRACES_SPAN_METRICS_ENABLED = "otel.traces.span.metrics.enabled";

  public static final String TRACE_OTEL_ENABLED = "trace.otel.enabled";
  public static final String TRACE_OTEL_EXPORTER = "trace.otel.exporter";

  public static final String OTLP_TRACES_ENDPOINT = "otlp.traces.endpoint";
  public static final String OTLP_TRACES_HEADERS = "otlp.traces.headers";
  public static final String OTLP_TRACES_PROTOCOL = "otlp.traces.protocol";
  public static final String OTLP_TRACES_COMPRESSION = "otlp.traces.compression";
  public static final String OTLP_TRACES_TIMEOUT = "otlp.traces.timeout";

  // OTLP Profiles — provisional, proto is still v1development
  public static final String OTLP_PROFILES_ENDPOINT = "otlp.profiles.endpoint";
  public static final String OTLP_PROFILES_HEADERS = "otlp.profiles.headers";
  public static final String OTLP_PROFILES_PROTOCOL = "otlp.profiles.protocol";
  public static final String OTLP_PROFILES_COMPRESSION = "otlp.profiles.compression";
  public static final String OTLP_PROFILES_TIMEOUT = "otlp.profiles.timeout";

  public enum Protocol {
    GRPC,
    HTTP_PROTOBUF,
    HTTP_JSON
  }

  public enum Compression {
    NONE,
    GZIP
  }

  public enum Temporality {
    CUMULATIVE,
    DELTA,
    LOWMEMORY
  }

  private OtlpConfig() {}
}
