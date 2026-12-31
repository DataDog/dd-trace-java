package datadog.trace.common.writer;

import static datadog.trace.agent.test.utils.OtelMetricCollector.collect;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.api.config.OtlpConfig.Protocol.GRPC;
import static datadog.trace.api.config.OtlpConfig.Protocol.HTTP_PROTOBUF;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.OTLP_WRITER_TYPE;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.sun.net.httpserver.HttpServer;
import datadog.trace.agent.test.utils.OtelMetricCollector;
import datadog.trace.agent.test.utils.OtelMetricCollector.DataPointEntry;
import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.sdk.OtelSdkSelfMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import okhttp3.Protocol;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The OTLP trace writer's span exporter and span processor metrics, end to end: {@link
 * WriterFactory} builds the writer with the OTel sink, and spans go through a tracer to a local
 * OTLP server. Its own JVM, so each exporter's name is its type's first. Cumulative temporality
 * makes {@code processed} report totals.
 */
@WithConfig(key = OTLP_METRICS_TEMPORALITY_PREFERENCE, value = "cumulative")
@Timeout(value = 30, unit = SECONDS)
class OtlpWriterHealthMetricsForkedTest extends DDCoreJavaSpecification {
  private static final String QUEUE_SIZE = "otel.sdk.processor.span.queue.size";
  private static final String ERROR_TYPE = "error.type";
  private final HealthMetrics sink = otelSink();

  @Test
  void otlpHttpExportsAreRecorded() throws IOException {
    // a 400 is not retried
    HttpServer server = httpServer(200, 400);
    try {
      exportTwoTraces(
          HTTP_PROTOBUF,
          "http://localhost:" + server.getAddress().getPort() + "/v1/traces"
      );
    } finally {
      server.stop(0);
    }
    assertExports("otlp_http_span_exporter/0", "400", "http.response.status_code", "200");
  }

  @Test
  void otlpGrpcExportsAreRecorded() throws IOException {
    try (MockWebServer server = new MockWebServer()) {
      server.setProtocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
      server.enqueue(grpcResponse(0));
      server.enqueue(grpcResponse(16));
      server.start();
      exportTwoTraces(GRPC, "http://localhost:" + server.getPort());
    }
    assertExports("otlp_grpc_span_exporter/0", "UNAUTHENTICATED", "rpc.status_code", "OK");
  }

  /**
   * Sends a trace of 2 spans, then one of 1 span, through a writer with the OTel sink, checking its
   * span processor, whose queue size reads the budget {@link WriterFactory} registered. Writers
   * built first with sinks that don't record exports mustn't take the exporter's name.
   */
  private void exportTwoTraces(OtlpConfig.Protocol protocol, String endpoint) {
    // never started, so only their senders need shutting down
    writer(protocol, endpoint, HealthMetrics.NO_OP).getSender().shutdown();
    // DD alone
    writer(protocol, endpoint, new HealthMetrics() {
    }).getSender().shutdown();
    long processedBefore = processedSpans();
    OtlpWriter writer = writer(protocol, endpoint, sink);
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    try {
      // WriterFactory registered the writer's span budget, which holds nothing yet
      assertEquals(0L, point(collect(), QUEUE_SIZE, null, null).value.longValue());
      writeTrace(tracer, writer, 2);
      writeTrace(tracer, writer, 1);
    } finally {
      tracer.close();
    }
    assertEquals(3L, processedSpans() - processedBefore, "processed spans");
    // closing unregistered the writer's budget
    assertTrue(collect().points(QUEUE_SIZE).isEmpty(), QUEUE_SIZE + " after close");
  }

  /**
   * The exports of {@code name}: 2 spans exported, then 1 failed with {@code errorType}, whose
   * {@code statusKey} status is also {@code errorType}.
   */
  private static void assertExports(
      String name,
      String errorType,
      String statusKey,
      String okStatus
  ) {
    OtelMetricCollector metrics = collect();
    String inflight = "otel.sdk.exporter.span.inflight";
    String exported = "otel.sdk.exporter.span.exported";
    String duration = "otel.sdk.exporter.operation.duration";
    assertEquals(0L, point(metrics, inflight, name, null).value.longValue());
    DataPointEntry success = point(metrics, exported, name, null);
    assertEquals(2L, success.value.longValue());
    assertEquals("localhost", success.attrs.get("server.address"));
    assertEquals(1L, point(metrics, exported, name, errorType).value.longValue());
    assertEquals(okStatus, point(metrics, duration, name, null).attrs.get(statusKey));
    assertEquals(errorType, point(metrics, duration, name, errorType).attrs.get(statusKey));
  }

  /**
   * An OTLP writer built by {@link WriterFactory}, as the tracer builds it, with {@code sink}.
   */
  private static OtlpWriter writer(
      OtlpConfig.Protocol protocol,
      String endpoint,
      HealthMetrics sink
  ) {
    Config config = mock(Config.class);
    when(config.getOtlpTracesEndpoint()).thenReturn(endpoint);
    when(config.getOtlpTracesProtocol()).thenReturn(protocol);
    when(config.getOtlpTracesCompression()).thenReturn(OtlpConfig.Compression.NONE);
    // a mock's 0 would disable the span budget, and with it the queue size
    when(config.getTraceWriterSpanBudget()).thenReturn(20_000);
    // the OTLP branch consults neither the shared communication objects nor the sampler
    return assertInstanceOf(
        OtlpWriter.class,
        WriterFactory.createWriter(config, null, null, null, sink, OTLP_WRITER_TYPE)
    );
  }

  /**
   * Writes a trace of {@code spans} spans through {@code tracer}, then flushes {@code writer}.
   */
  private static void writeTrace(CoreTracer tracer, OtlpWriter writer, int spans) {
    AgentSpan root = tracer.buildSpan("test", "root").start();
    for (int i = 1; i < spans; i++) {
      tracer.buildSpan("test", "child").asChildOf(root).start().finish();
    }
    root.finish();
    assertTrue(writer.flush(), "the writer should flush");
  }

  /**
   * An OTLP HTTP server answering its requests with {@code statuses}, in order.
   */
  private static HttpServer httpServer(Integer... statuses) throws IOException {
    Queue<Integer> responses = new ArrayDeque<>(asList(statuses));
    HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext("/v1/traces", exchange -> {
      exchange.sendResponseHeaders(responses.remove(), -1);
      exchange.close();
    });
    server.start();
    return server;
  }

  /**
   * A gRPC "trailers-only" response: the status arrives with the headers.
   */
  private static MockResponse grpcResponse(int grpcStatus) {
    return new MockResponse()
      .setResponseCode(200)
      .addHeader("content-type", "application/grpc")
      .addHeader("grpc-status", String.valueOf(grpcStatus));
  }

  private static HealthMetrics otelSink() {
    Config config = mock(Config.class);
    when(config.isOtelSdkSelfMonitoringMetricsActive()).thenReturn(true);
    return OtelSdkSelfMonitoring.healthMetrics(config);
  }

  /**
   * The total of spans the processor handed to the exporter.
   */
  private static long processedSpans() {
    return collect()
      .points("otel.sdk.processor.span.processed")
      .stream()
      .filter(p -> !p.attrs.containsKey(ERROR_TYPE))
      .mapToLong(p -> p.value.longValue())
      .sum();
  }

  /**
   * The only point of {@code metric} with {@code errorType}, for exporter {@code name} unless it is
   * null.
   */
  private static DataPointEntry point(
      OtelMetricCollector metrics,
      String metric,
      String name,
      String errorType
  ) {
    List<DataPointEntry> points = metrics
      .points(metric)
      .stream()
      .filter(p -> name == null || name.equals(p.attrs.get("otel.component.name")))
      .filter(p -> errorType == null
          ? !p.attrs.containsKey(ERROR_TYPE)
          : errorType.equals(p.attrs.get(ERROR_TYPE)))
      .collect(toList());
    assertEquals(1, points.size(), metric + " points of " + name + " with " + errorType);
    return points.get(0);
  }
}
