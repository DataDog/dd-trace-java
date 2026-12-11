package datadog.trace.core.otlp.logs;

import static datadog.trace.core.monitor.OtelExporterId.Signal.LOG;
import static datadog.trace.util.AgentThreadFactory.AgentThread.OTLP_LOGS_EXPORTER;
import static datadog.trace.util.AgentThreadFactory.newAgentThread;

import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.telemetry.OtlpTelemetry;
import datadog.trace.common.writer.RemoteApi;
import datadog.trace.core.monitor.ExportRecorder;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.monitor.OtelExporterId;
import datadog.trace.core.otlp.common.OtlpGrpcSender;
import datadog.trace.core.otlp.common.OtlpHttpSender;
import datadog.trace.core.otlp.common.OtlpPayload;
import datadog.trace.core.otlp.common.OtlpSender;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Periodic service to collect OpenTelemetry logs and export them over OTLP. */
public final class OtlpLogsService {
  private static final Logger LOGGER = LoggerFactory.getLogger(OtlpLogsService.class);

  // Created on first use rather than at class initialization, which a native image can run at
  // build time, before the runtime settings are known
  @Nullable private static volatile OtlpLogsService instance;

  private final int intervalMillis;
  private final OtlpLogsCollector collector;
  private final OtlpSender sender;

  /** The identity of this service's sender; null when there is no sender. */
  private final OtelExporterId exporter;

  private volatile ExportRecorder exportRecorder = ExportRecorder.NO_OP;

  private volatile Thread exporterThread;

  /**
   * Returns the service of the process, created on first use.
   *
   * @return the service
   */
  public static OtlpLogsService get() {
    OtlpLogsService service = instance;
    if (service == null) {
      synchronized (OtlpLogsService.class) {
        service = instance;
        if (service == null) {
          service = new OtlpLogsService(Config.get());
          instance = service;
        }
      }
    }
    return service;
  }

  OtlpLogsService(Config config) {
    intervalMillis = config.getOtlpLogsConfig().interval();
    switch (config.getOtlpLogsConfig().protocol()) {
      case GRPC:
        this.collector = OtlpLogsProtoCollector.INSTANCE;
        this.sender =
            new OtlpGrpcSender(
                config.getOtlpLogsEndpoint(),
                "/opentelemetry.proto.collector.logs.v1.LogsService/Export",
                config.getOtlpLogsHeaders(),
                config.getOtlpLogsConfig().otlpTimeout(),
                config.getOtlpLogsConfig().compression());
        break;
      case HTTP_PROTOBUF:
        this.collector = OtlpLogsProtoCollector.INSTANCE;
        this.sender =
            new OtlpHttpSender(
                config.getOtlpLogsEndpoint(),
                "/v1/logs",
                config.getOtlpLogsHeaders(),
                config.getOtlpLogsConfig().otlpTimeout(),
                config.getOtlpLogsConfig().compression());
        break;
      case HTTP_JSON:
        this.collector = OtlpLogsJsonCollector.INSTANCE;
        this.sender =
            new OtlpHttpSender(
                config.getOtlpLogsEndpoint(),
                "/v1/logs",
                config.getOtlpLogsHeaders(),
                config.getOtlpLogsConfig().otlpTimeout(),
                config.getOtlpLogsConfig().compression());
        break;
      default:
        LOGGER.debug("Unsupported OTLP logs protocol: {}", config.getOtlpLogsConfig().protocol());
        this.collector = null;
        this.sender = null;
    }
    this.exporter = exporterId(config.getOtlpLogsConfig().protocol(), sender);
  }

  @VisibleForTesting
  OtlpLogsService(
      OtlpLogsCollector collector,
      OtlpSender sender,
      OtlpConfig.Protocol protocol,
      int intervalMillis) {
    this.intervalMillis = intervalMillis;
    this.collector = collector;
    this.sender = sender;
    this.exporter = exporterId(protocol, sender);
  }

  private static OtelExporterId exporterId(OtlpConfig.Protocol protocol, OtlpSender sender) {
    return sender == null ? null : OtelExporterId.otlp(LOG, protocol, sender.destination());
  }

  @VisibleForTesting
  OtlpSender getSender() {
    return sender;
  }

  @VisibleForTesting
  OtlpLogsCollector getCollector() {
    return collector;
  }

  @VisibleForTesting
  OtelExporterId getExporter() {
    return exporter;
  }

  /** Starts the exporter thread, reporting each export to {@code healthMetrics}. */
  public void start(HealthMetrics healthMetrics) {
    if (sender == null) {
      return;
    }

    recordExportsTo(healthMetrics);

    exporterThread = newAgentThread(OTLP_LOGS_EXPORTER, this::export);
    exporterThread.start();
  }

  /** Reports each export from now on to {@code healthMetrics}. */
  @VisibleForTesting
  void recordExportsTo(HealthMetrics healthMetrics) {
    this.exportRecorder = ExportRecorder.create(healthMetrics, exporter);
  }

  public void flush() {
    Thread thread = exporterThread;
    if (thread != null) {
      thread.interrupt();
    }
  }

  public void shutdown() {
    Thread thread = exporterThread;
    if (thread != null) {
      exporterThread = null;
      thread.interrupt();
      try {
        thread.join(1_000);
      } catch (InterruptedException ignore) {
        // don't set interrupt flag as we're mid-shutdown
      }
    }
    if (sender != null) {
      sender.shutdown();
    }
  }

  private void export() {
    while (Thread.currentThread() == exporterThread) {
      exportBatch();
    }
  }

  /** Collects and sends one batch of logs, waiting up to the export interval for them. */
  @VisibleForTesting
  void exportBatch() {
    ExportRecorder.Export export = null;
    try {
      OtlpPayload payload = collector.waitForLogs(intervalMillis);
      if (payload != OtlpPayload.EMPTY) {
        int logRecordCount = payload.getItemCount();
        export = exportRecorder.start(logRecordCount);
        RemoteApi.Response response = sender.send(payload);
        export.finish(response);
        if (response.success()) {
          OtlpTelemetry.getInstance().onLogRecordsSubmitted(logRecordCount);
        }
      }
    } catch (RuntimeException e) {
      if (export != null) {
        export.failure(e);
      }
      LOGGER.debug("Uncaught exception exporting logs", e);
    } catch (Error e) {
      // end the started export so inflight comes back down, then let the Error end the thread
      if (export != null) {
        export.failure(e);
      }
      throw e;
    }
  }
}
