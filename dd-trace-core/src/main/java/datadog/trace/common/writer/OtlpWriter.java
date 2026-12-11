package datadog.trace.common.writer;

import static datadog.trace.api.ConfigDefaults.DEFAULT_OTLP_GRPC_TRACES_ENDPOINT;
import static datadog.trace.api.ConfigDefaults.DEFAULT_OTLP_HTTP_PORT;
import static datadog.trace.api.ConfigDefaults.DEFAULT_OTLP_HTTP_TRACES_ENDPOINT;
import static datadog.trace.api.ConfigDefaults.DEFAULT_OTLP_TRACES_TIMEOUT;
import static datadog.trace.core.monitor.OtelExporterId.Signal.SPAN;
import datadog.communication.ddagent.DroppingPolicy;
import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.common.sampling.SingleSpanSampler;
import datadog.trace.common.writer.ddagent.Prioritization;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.core.monitor.ExportRecorder;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.monitor.OtelExporterId;
import datadog.trace.core.otlp.common.OtlpGrpcSender;
import datadog.trace.core.otlp.common.OtlpHttpSender;
import datadog.trace.core.otlp.common.OtlpSender;
import datadog.trace.core.otlp.trace.OtlpTraceCollector;
import datadog.trace.core.otlp.trace.OtlpTraceJsonCollector;
import datadog.trace.core.otlp.trace.OtlpTraceProtoCollector;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class OtlpWriter extends RemoteWriter {
  private static final int BUFFER_SIZE = 1024;
  private static final String HTTP_TRACES_SIGNAL_PATH = "/" + DEFAULT_OTLP_HTTP_TRACES_ENDPOINT;
  private static final String GRPC_TRACES_SIGNAL_PATH = "/" + DEFAULT_OTLP_GRPC_TRACES_ENDPOINT;
  private static final String DEFAULT_OTLP_HTTP_ENDPOINT =
      "http://localhost:" + DEFAULT_OTLP_HTTP_PORT + HTTP_TRACES_SIGNAL_PATH;

  public static OtlpWriterBuilder builder() {
    return new OtlpWriterBuilder();
  }

  private final OtlpSender sender;

  OtlpWriter(
      TraceProcessingWorker worker,
      PayloadDispatcher dispatcher,
      OtlpSender sender,
      HealthMetrics healthMetrics,
      int flushTimeout,
      TimeUnit flushTimeoutUnit,
      boolean alwaysFlush
  ) {
    super(worker, dispatcher, healthMetrics, flushTimeout, flushTimeoutUnit, alwaysFlush);
    this.sender = sender;
  }

  @Override
  public void close() {
    super.close();
    sender.shutdown();
  }

  // only used by tests
  OtlpSender getSender() {
    return sender;
  }

  public static class OtlpWriterBuilder {
    private String endpoint = DEFAULT_OTLP_HTTP_ENDPOINT;
    private Map<String, String> headers = Collections.emptyMap();
    private int timeoutMillis = DEFAULT_OTLP_TRACES_TIMEOUT;
    private OtlpConfig.Protocol protocol = OtlpConfig.Protocol.HTTP_PROTOBUF;
    private OtlpConfig.Compression compression = OtlpConfig.Compression.NONE;
    private int traceBufferSize = BUFFER_SIZE;
    private SpanBudget spanBudget;
    private int flushIntervalMilliseconds = 1000;
    private int flushTimeout = 1;
    private TimeUnit flushTimeoutUnit = TimeUnit.SECONDS;
    private boolean alwaysFlush = false;
    private SingleSpanSampler singleSpanSampler;
    private HealthMetrics healthMetrics = HealthMetrics.NO_OP;
    private OtlpSender sender;

    public OtlpWriterBuilder endpoint(String endpoint) {
      this.endpoint = endpoint;
      return this;
    }

    public OtlpWriterBuilder headers(Map<String, String> headers) {
      this.headers = headers;
      return this;
    }

    public OtlpWriterBuilder timeoutMillis(int timeoutMillis) {
      this.timeoutMillis = timeoutMillis;
      return this;
    }

    public OtlpWriterBuilder protocol(OtlpConfig.Protocol protocol) {
      this.protocol = protocol;
      return this;
    }

    public OtlpWriterBuilder compression(OtlpConfig.Compression compression) {
      this.compression = compression;
      return this;
    }

    /**
     * The span budget the writer's queues count traces against; by default, the configured one.
     */
    public OtlpWriterBuilder spanBudget(SpanBudget spanBudget) {
      this.spanBudget = spanBudget;
      return this;
    }

    public OtlpWriterBuilder traceBufferSize(int traceBufferSize) {
      this.traceBufferSize = traceBufferSize;
      return this;
    }

    public OtlpWriterBuilder flushIntervalMilliseconds(int flushIntervalMilliseconds) {
      this.flushIntervalMilliseconds = flushIntervalMilliseconds;
      return this;
    }

    public OtlpWriterBuilder flushTimeout(int flushTimeout, TimeUnit flushTimeoutUnit) {
      this.flushTimeout = flushTimeout;
      this.flushTimeoutUnit = flushTimeoutUnit;
      return this;
    }

    public OtlpWriterBuilder alwaysFlush(boolean alwaysFlush) {
      this.alwaysFlush = alwaysFlush;
      return this;
    }

    public OtlpWriterBuilder spanSamplingRules(SingleSpanSampler singleSpanSampler) {
      this.singleSpanSampler = singleSpanSampler;
      return this;
    }

    public OtlpWriterBuilder healthMetrics(HealthMetrics healthMetrics) {
      this.healthMetrics = healthMetrics;
      return this;
    }

    OtlpWriterBuilder sender(OtlpSender sender) {
      this.sender = sender;
      return this;
    }

    public OtlpWriter build() {
      if (sender == null) {
        sender = protocol == OtlpConfig.Protocol.GRPC
            ? new OtlpGrpcSender(
                endpoint,
                GRPC_TRACES_SIGNAL_PATH,
                headers,
                timeoutMillis,
                compression
        )
            : new OtlpHttpSender(
                endpoint,
                HTTP_TRACES_SIGNAL_PATH,
                headers,
                timeoutMillis,
                compression
        );
      }

      final OtlpTraceCollector collector = protocol == OtlpConfig.Protocol.HTTP_JSON
          ? new OtlpTraceJsonCollector()
          : new OtlpTraceProtoCollector();
      // skip building the exporter identity when the sink won't record exports
      final ExportRecorder exportRecorder = healthMetrics.recordsExports()
          ? ExportRecorder.create(
              healthMetrics,
              OtelExporterId.otlp(SPAN, protocol, sender.destination())
      )
          : ExportRecorder.NO_OP;
      final OtlpPayloadDispatcher dispatcher =
          new OtlpPayloadDispatcher(sender, collector, exportRecorder);
      final TraceProcessingWorker worker = new TraceProcessingWorker(
          traceBufferSize,
          spanBudget != null
          ? spanBudget
          : (Prioritization.FAST_LANE).spanBudget(Config.get().getTraceWriterSpanBudget()),
          healthMetrics,
          dispatcher,
          DroppingPolicy.DISABLED,
          Prioritization.FAST_LANE,
          flushIntervalMilliseconds,
          TimeUnit.MILLISECONDS,
          singleSpanSampler
      );

      return new OtlpWriter(
          worker,
          dispatcher,
          sender,
          healthMetrics,
          flushTimeout,
          flushTimeoutUnit,
          alwaysFlush
      );
    }
  }
}
