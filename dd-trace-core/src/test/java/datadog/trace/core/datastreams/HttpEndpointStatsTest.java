package datadog.trace.core.datastreams;

import static datadog.trace.api.DDTags.PATHWAY_HASH;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.metrics.api.Histogram;
import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.common.metrics.Sink;
import datadog.trace.common.sampling.Sampler;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreSpan;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class HttpEndpointStatsTest extends DDCoreJavaSpecification {
  private static final long BUCKET = TimeUnit.SECONDS.toNanos(10);
  private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
  private static final String ROUTE = "/orders/{id}";
  private static final String URL = "http://localhost:8080/orders/123?token=abc";

  private final ControllableTimeSource timeSource = new ControllableTimeSource();
  private final List<StatsBucket> written = Collections.synchronizedList(new ArrayList<>());
  private final ListWriter traces = new ListWriter();
  private DefaultDataStreamsMonitoring monitoring;
  private CoreTracer tracer;

  @BeforeAll
  static void useRealHistograms() {
    Histograms.register(DDSketchHistograms.FACTORY);
  }

  @BeforeEach
  void useARealisticClock() {
    timeSource.set(1_790_000_000_000_000_000L);
  }

  @Test
  void countsCallsErrorsAndLatencyPerRouteAndStatus() {
    start(null, true);
    String hash = request("GET", ROUTE, URL, 200, false, 20 * MS);
    assertEquals(hash, request("GET", ROUTE, URL, 200, false, 40 * MS));
    request("GET", ROUTE, URL, 500, true, 300 * MS);
    request("POST", ROUTE, URL, 200, false, 5 * MS);

    Map<String, Histogram> stats = stats();
    assertEquals(3, stats.size(), stats.keySet().toString());
    Histogram ok = stats.get(hash + " GET /orders/{id} 200 false");
    assertEquals(2, ok.getCount());
    assertEquals(0.020, ok.getMinValue(), 0.0004);
    assertEquals(0.040, ok.getMaxValue(), 0.0008);
    assertEquals(1, stats.get(hash + " GET /orders/{id} 500 true").getCount());
    assertEquals(1, stats.get(hash + " POST /orders/{id} 200 false").getCount());
  }

  @Test
  void aTrackedRootReportsUnderItsTransactionHash() {
    start("GET /orders/{id}", true);
    String tracked = request("GET", ROUTE, URL, 200, false, MS);
    String untracked = request("GET", "/health", "http://localhost/health", 200, false, MS);
    assertNotEquals(tracked, untracked);

    Map<String, Histogram> stats = stats();
    assertEquals(2, stats.size());
    assertTrue(stats.containsKey(tracked + " GET /orders/{id} 200 false"), stats.toString());
    assertTrue(stats.containsKey(untracked + " GET /health 200 false"), stats.toString());
    for (StatsGroup group : written.get(0).getGroups()) {
      boolean root = Long.toUnsignedString(group.getHash()).equals(tracked);
      assertEquals(root, group.getTags().getBusinessTransaction() != null);
    }
  }

  @Test
  void anUnroutedRequestUsesTheSimplifiedUrl() {
    start(null, true);
    String hash = request("GET", null, URL, 404, false, MS);
    request("GET", "*", URL, 404, false, MS);
    request("GET", null, null, 404, false, MS);

    Map<String, Histogram> stats = stats();
    assertEquals(2, stats.get(hash + " GET /orders/{param:int} 404 false").getCount());
    assertEquals(1, stats.get(hash + " GET  404 false").getCount());
  }

  @Test
  void aLongRunningSpanCountsOnceWhenItFinishes() {
    start(null, true);
    DDSpan span = open(Tags.SPAN_KIND_SERVER);
    span.setTag(Tags.HTTP_METHOD, "GET").setTag(Tags.HTTP_ROUTE, ROUTE);
    monitoring.reportHttpEndpoints(Collections.singletonList(span));
    timeSource.advance(MS);
    span.setLongRunningVersion(1);
    monitoring.reportHttpEndpoints(Collections.singletonList(span));
    span.finish();

    Map<String, Histogram> stats = stats();
    assertEquals(1, stats.size());
    assertEquals(1, stats.values().iterator().next().getCount());
  }

  @Test
  void onlyServerSpansWithAnHttpCheckpointCount() {
    start(null, true);
    DDSpan client = open(Tags.SPAN_KIND_CLIENT);
    client.setTag(Tags.HTTP_METHOD, "GET");
    timeSource.advance(MS);
    client.finish();

    AgentSpan noCheckpoint =
        tracer.buildSpan("test", "http").withTag(Tags.SPAN_KIND, Tags.SPAN_KIND_SERVER).start();
    noCheckpoint.setTag(Tags.HTTP_METHOD, "GET");
    timeSource.advance(MS);
    noCheckpoint.finish();

    AgentSpan grpc =
        tracer.buildSpan("test", "grpc").withTag(Tags.SPAN_KIND, Tags.SPAN_KIND_SERVER).start();
    monitoring.setCheckpoint(
        grpc, DataStreamsContext.fromTags(DataStreamsTags.create("grpc", INBOUND)));
    timeSource.advance(MS);
    grpc.finish();

    assertTrue(stats().isEmpty());
    assertFalse(written.isEmpty());
  }

  @Test
  void aLaterCheckpointOnTheServerSpanDoesNotTakeTheCall() {
    start(null, true);
    DDSpan span = open(Tags.SPAN_KIND_SERVER);
    String httpHash = (String) span.getTag(PATHWAY_HASH);
    span.setTag(Tags.HTTP_METHOD, "GET").setTag(Tags.HTTP_ROUTE, ROUTE);
    monitoring.setCheckpoint(
        span, DataStreamsContext.fromTags(DataStreamsTags.create("kafka", OUTBOUND, "orders")));
    assertNotEquals(httpHash, span.getTag(PATHWAY_HASH));
    timeSource.advance(MS);
    span.finish();

    assertEquals(Collections.singleton(httpHash + " GET /orders/{id} 0 false"), stats().keySet());
  }

  @Test
  void sampledOutTracesAreCounted() {
    start(
        null,
        true,
        new Sampler() {
          @Override
          public <T extends CoreSpan<T>> boolean sample(T span) {
            return false;
          }
        });
    String hash = request("GET", ROUTE, URL, 200, false, MS);
    assertTrue(traces.isEmpty());
    assertEquals(1, stats().get(hash + " GET /orders/{id} 200 false").getCount());
  }

  @Test
  void aCallBelongsToTheBucketItEndsIn() {
    start(null, true);
    request("GET", ROUTE, URL, 200, false, BUCKET + MS);
    stats();
    assertEquals(2, written.size());
    for (StatsBucket bucket : written) {
      assertEquals(bucket.getGroups().isEmpty(), bucket.getHttpEndpoints() != null);
    }
  }

  @Test
  void routesOverTheCapShareOneValue() {
    start(null, true);
    HttpEndpointStats stats = new HttpEndpointStats();
    int extra = 40;
    for (int i = 0; i < HttpEndpointStats.MAX_ROUTES + extra; i++) {
      stats.add(call("/r" + i));
    }
    stats.add(call("/r0"));

    assertEquals(HttpEndpointStats.MAX_ROUTES + 1, stats.entries().size());
    double calls = 0;
    for (Map.Entry<HttpEndpointStats.Key, Histogram> entry : stats.entries()) {
      calls += entry.getValue().getCount();
      if (entry.getKey().route.equals(HttpEndpointStats.OVERFLOW_ROUTE)) {
        assertEquals("", entry.getKey().method);
        assertEquals(extra, entry.getValue().getCount());
      }
      if (entry.getKey().route.equals("/r0")) {
        assertEquals(2, entry.getValue().getCount());
      }
    }
    assertEquals(HttpEndpointStats.MAX_ROUTES + extra + 1, calls);
  }

  @Test
  void nothingIsCollectedWhenOff() {
    start(null, false);
    String hash = request("GET", ROUTE, URL, 200, false, MS);
    assertTrue(stats().isEmpty());
    assertEquals(1, written.size());
    assertNull(written.get(0).getHttpEndpoints());
    assertEquals(
        hash, Long.toUnsignedString(written.get(0).getGroups().iterator().next().getHash()));
  }

  private static HttpServerCall call(String route) {
    return new HttpServerCall(1, null, "GET", route, null, (short) 200, false, 0, MS);
  }

  private void start(String transactions, boolean enabled) {
    start(transactions, enabled, null);
  }

  private void start(String transactions, boolean enabled, Sampler sampler) {
    TraceConfig traceConfig = mock(TraceConfig.class);
    when(traceConfig.isDataStreamsEnabled()).thenReturn(true);
    DDAgentFeaturesDiscovery features = mock(DDAgentFeaturesDiscovery.class);
    when(features.supportsDataStreams()).thenReturn(true);
    monitoring =
        new DefaultDataStreamsMonitoring(
            mock(Sink.class),
            features,
            timeSource,
            () -> traceConfig,
            (Collection<StatsBucket> buckets, String service) -> written.addAll(buckets),
            BUCKET,
            transactions,
            enabled);
    CoreTracer.CoreTracerBuilder builder =
        tracerBuilder().writer(traces).timeSource(timeSource).dataStreamsMonitoring(monitoring);
    if (sampler != null) {
      builder.sampler(sampler);
    }
    tracer = builder.build();
  }

  private DDSpan open(String kind) {
    AgentSpan span = tracer.buildSpan("test", "http").withTag(Tags.SPAN_KIND, kind).start();
    monitoring.setCheckpoint(span, DataStreamsContext.forHttpServer());
    return (DDSpan) span;
  }

  private String request(
      String method, String route, String url, int status, boolean error, long nanos) {
    DDSpan span = open(Tags.SPAN_KIND_SERVER);
    monitoring.resolveHttpServerCheckpoint(
        span, method, url == null ? null : java.net.URI.create(url).getPath());
    String hash = (String) span.getTag(PATHWAY_HASH);
    span.setTag(Tags.HTTP_METHOD, method);
    span.setTag(Tags.HTTP_ROUTE, route);
    span.setTag(Tags.HTTP_URL, url);
    span.setHttpStatusCode(status);
    span.setError(error);
    timeSource.advance(nanos);
    span.finish();
    return hash;
  }

  private Map<String, Histogram> stats() {
    monitoring.close();
    Map<String, Histogram> stats = new TreeMap<>();
    for (StatsBucket bucket : written) {
      if (bucket.getHttpEndpoints() == null) {
        continue;
      }
      for (Map.Entry<HttpEndpointStats.Key, Histogram> entry :
          bucket.getHttpEndpoints().entries()) {
        HttpEndpointStats.Key key = entry.getKey();
        assertNull(
            stats.put(
                String.join(
                    " ",
                    Long.toUnsignedString(key.hash),
                    key.method,
                    key.route,
                    String.valueOf(key.statusCode),
                    String.valueOf(key.error)),
                entry.getValue()));
      }
    }
    return stats;
  }
}
