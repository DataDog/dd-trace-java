package datadog.trace.core.otlp.logs;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_ENDPOINT;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_PROTOBUF;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.utils.OtelMetricCollector;
import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.api.Config;
import datadog.trace.common.writer.RemoteApi;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.common.OtlpHttpSender;
import datadog.trace.core.otlp.common.OtlpPayload;
import datadog.trace.core.otlp.common.OtlpSender;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class OtlpLogsServiceTest {
  private static final int LOG_RECORDS = 3;
  private static final String INFLIGHT = "otel.sdk.exporter.log.inflight";
  private static final String EXPORTED = "otel.sdk.exporter.log.exported";
  private static final String DURATION = "otel.sdk.exporter.operation.duration";
  private static final OtlpPayload PAYLOAD = new OtlpPayload(
      ByteBuffer.wrap(new byte[] {1, 2, 3}),
      OtlpPayload.PROTOBUF_CONTENT_TYPE,
      LOG_RECORDS
  );

  @BeforeAll
  static void registerHistogramFactory() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @Test
  void httpJsonProtocolUsesJsonCollectorAndConfiguredEndpoint() {
    Properties properties = new Properties();
    properties.setProperty(OTLP_LOGS_PROTOCOL, "http/json");
    properties.setProperty(OTLP_LOGS_ENDPOINT, "http://localhost:4318/v1/logs");

    OtlpLogsService service = new OtlpLogsService(Config.get(properties));

    assertInstanceOf(OtlpLogsJsonCollector.class, service.getCollector());
    OtlpHttpSender sender = assertInstanceOf(OtlpHttpSender.class, service.getSender());
    assertEquals("http://localhost:4318/v1/logs", sender.destination().toString());
  }

  @TableTest({
    "protocol      | exporterType               ",
    "grpc          | otlp_grpc_log_exporter     ",
    "http/protobuf | otlp_http_log_exporter     ",
    "http/json     | otlp_http_json_log_exporter"
  })
  void exporterTypeFollowsTheConfiguredProtocol(String protocol, String exporterType) {
    Properties properties = new Properties();
    properties.setProperty(OTLP_LOGS_PROTOCOL, protocol);

    OtlpLogsService service = new OtlpLogsService(Config.get(properties));
    try {
      assertEquals(exporterType, service.getExporter().component().type());
    } finally {
      service.getSender().shutdown();
    }
  }

  @Test
  void exportsAreRecordedOnceTheSinkIsAttached() {
    OtlpLogsService service = service(sender(RemoteApi.Response.success(200)));
    String name = service.getExporter().component().name();
    // no sink yet: nothing recorded
    service.exportBatch();
    assertTrue(points(collect(), EXPORTED, name).isEmpty());

    service.recordExportsTo(otelSink());
    service.exportBatch();
    OtelMetricCollector collector = collect();

    assertEquals(0L, onlyPoint(collector, INFLIGHT, name).value.longValue());
    DataPointEntry exported = onlyPoint(collector, EXPORTED, name);
    assertEquals((long) LOG_RECORDS, exported.value.longValue());
    assertEquals("otlp_http_log_exporter", exported.attrs.get("otel.component.type"));
    assertEquals("collector", exported.attrs.get("server.address"));
    assertEquals("4318", exported.attrs.get("server.port"));
    assertNull(exported.attrs.get("error.type"));
    assertEquals("200", onlyPoint(collector, DURATION, name).attrs.get("http.response.status_code"));
  }

  @Test
  void failedResponsesAndExceptionsAreRecordedAsFailures() {
    OtlpSender sender = sender(RemoteApi.Response.failed(503));
    OtlpLogsService service = service(sender);
    service.recordExportsTo(otelSink());
    String name = service.getExporter().component().name();
    // a failed response
    service.exportBatch();
    when(sender.send(PAYLOAD)).thenThrow(new IllegalStateException("boom"));
    // a thrown exception is recorded, then swallowed as before
    service.exportBatch();
    doThrow(new StackOverflowError()).when(sender).send(PAYLOAD);
    // recorded, then rethrown
    assertThrows(StackOverflowError.class, service::exportBatch);

    OtelMetricCollector collector = collect();
    assertEquals(0L, onlyPoint(collector, INFLIGHT, name).value.longValue());
    List<DataPointEntry> exported = points(collector, EXPORTED, name);
    assertEquals(3, exported.size());
    for (DataPointEntry point : exported) {
      assertEquals((long) LOG_RECORDS, point.value.longValue());
    }
    assertTrue(exported
      .stream()
      .anyMatch(p -> "503".equals(p.attrs.get("error.type"))));
    assertTrue(exported
      .stream()
      .anyMatch(p -> "java.lang.IllegalStateException".equals(p.attrs.get("error.type")))
    );
    assertTrue(exported
      .stream()
      .anyMatch(p -> "java.lang.StackOverflowError".equals(p.attrs.get("error.type")))
    );
  }

  @Test
  void startedServiceRecordsExportsFromItsExporterThread() throws Exception {
    CountDownLatch secondCollection = new CountDownLatch(1);
    OtlpLogsCollector collector = new FixedCollector() {
      private int collections;

      @Override
      public OtlpPayload waitForLogs(int intervalMillis) {
        if (++collections == 1) {
          return PAYLOAD;
        }
        // the first export has finished
        secondCollection.countDown();
        try {
          // idle like the real collector until shutdown
          Thread.sleep(intervalMillis);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return OtlpPayload.EMPTY;
      }
    };
    OtlpLogsService service =
        new OtlpLogsService(
            collector,
            sender(RemoteApi.Response.success(200)),
            HTTP_PROTOBUF,
            10_000
    );

    service.start(otelSink());
    assertTrue(secondCollection.await(10, SECONDS));
    service.shutdown();

    String name = service.getExporter().component().name();
    assertEquals((long) LOG_RECORDS, onlyPoint(collect(), EXPORTED, name).value.longValue());
  }

  /**
   * Returns the same payload of {@link #LOG_RECORDS} records on every collection.
   */
  private static class FixedCollector extends OtlpLogsCollector {
    @Override
    public OtlpPayload waitForLogs(int intervalMillis) {
      return PAYLOAD;
    }
  }

  /**
   * A service with no exporter thread: the test drives each export with exportBatch().
   */
  private static OtlpLogsService service(OtlpSender sender) {
    return new OtlpLogsService(new FixedCollector(), sender, HTTP_PROTOBUF, 0);
  }

  private static OtlpSender sender(RemoteApi.Response response) {
    OtlpSender sender = mock(OtlpSender.class);
    when(sender.destination()).thenReturn(HttpUrl.get("http://collector:4318/v1/logs"));
    when(sender.send(PAYLOAD)).thenReturn(response);
    return sender;
  }

  /**
   * The OTel SDK self-monitoring sink, as the tracer selects it when the gate is on.
   */
  private static HealthMetrics otelSink() {
    Config config = mock(Config.class);
    when(config.isOtelSdkSelfMonitoringMetricsActive()).thenReturn(true);
    HealthMetrics sink = OtelSdkSelfMonitoring.healthMetrics(config);
    assertNotNull(sink);
    return sink;
  }

  /**
   * The points of {@code metric} from the component named {@code componentName}.
   */
  private static List<DataPointEntry> points(
      OtelMetricCollector collector,
      String metric,
      String componentName
  ) {
    return collector
      .points(metric)
      .stream()
      .filter(point -> componentName.equals(point.attrs.get("otel.component.name")))
      .collect(toList());
  }

  private static DataPointEntry onlyPoint(
      OtelMetricCollector collector,
      String metric,
      String componentName
  ) {
    List<DataPointEntry> points = points(collector, metric, componentName);
    assertEquals(1, points.size(), metric + " points of " + componentName);
    return points.get(0);
  }
}
