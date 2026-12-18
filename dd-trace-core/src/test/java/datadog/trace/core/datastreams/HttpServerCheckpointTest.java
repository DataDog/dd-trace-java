package datadog.trace.core.datastreams;

import static datadog.trace.api.datastreams.DataStreamsContext.forHttpClient;
import static datadog.trace.api.datastreams.DataStreamsContext.forHttpServer;
import static datadog.trace.api.datastreams.DataStreamsContext.fromTags;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SMART_NULLS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.trace.api.Config;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.common.metrics.Sink;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.util.FNV64Hash;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpServerCheckpointTest extends DDCoreJavaSpecification {
  private ControllableTimeSource timeSource;
  private List<StatsPoint> submitted;
  private DefaultDataStreamsMonitoring dataStreams;

  @BeforeEach
  void setup() {
    timeSource = new ControllableTimeSource();
    submitted = new ArrayList<>();
    DDAgentFeaturesDiscovery features = mock(DDAgentFeaturesDiscovery.class, RETURNS_SMART_NULLS);
    when(features.supportsDataStreams()).thenReturn(true);
    TraceConfig traceConfig = mock(TraceConfig.class, RETURNS_SMART_NULLS);
    when(traceConfig.isDataStreamsEnabled()).thenReturn(true);
    dataStreams =
        new DefaultDataStreamsMonitoring(
            mock(Sink.class),
            features,
            timeSource,
            () -> traceConfig,
            mock(DatastreamsPayloadWriter.class),
            Config.get().getDataStreamsBucketDurationNanoseconds()) {
          @Override
          public void add(StatsPoint statsPoint) {
            submitted.add(statsPoint);
          }
        };
  }

  private long nextSpanId = 1;

  private AgentSpan spanWith(DefaultPathwayContext pathway) {
    AgentSpanContext spanContext = mock(AgentSpanContext.class);
    when(spanContext.getPathwayContext()).thenReturn(pathway);
    AgentSpan span = mock(AgentSpan.class);
    when(span.spanContext()).thenReturn(spanContext);
    when(span.getSpanId()).thenReturn(nextSpanId++);
    return span;
  }

  private StatsPoint immediateServerPoint() {
    DefaultPathwayContext pathway = new DefaultPathwayContext(timeSource, null);
    List<StatsPoint> points = new ArrayList<>();
    pathway.setCheckpoint(fromTags(forHttpServer().tags()), points::add);
    return points.get(0);
  }

  private static long aggregationHash(DataStreamsTags tags, long pathwayHash) {
    return FNV64Hash.continueHash(
        tags.getAggregationHash(), DataStreamsTags.longToBytes(pathwayHash), FNV64Hash.Version.v1);
  }

  @Test
  void serverPointIsHeldUntilTheRouteIsKnownAndKeepsItsHashes() {
    DefaultPathwayContext pathway = new DefaultPathwayContext(timeSource, null);
    AgentSpan span = spanWith(pathway);
    StatsPoint expected = immediateServerPoint();

    dataStreams.setCheckpoint(span, forHttpServer());
    assertTrue(submitted.isEmpty());
    assertEquals(expected.getHash(), pathway.getHash());

    dataStreams.setCheckpoint(
        span, fromTags(DataStreamsTags.create("kafka", OUTBOUND, "orders", null, null)));
    assertEquals(1, submitted.size());
    StatsPoint produce = submitted.get(0);
    assertEquals(expected.getHash(), produce.getParentHash());

    dataStreams.submitHttpServerCheckpoint(span, "GET", "/orders/{id}");
    dataStreams.submitHttpServerCheckpoint(span, "GET", "/orders/{id}");

    assertEquals(2, submitted.size());
    StatsPoint server = submitted.get(1);
    assertEquals("http_route:GET /orders/{id}", server.getTags().getHttpRoute());
    assertEquals(expected.getHash(), server.getHash());
    assertEquals(0L, server.getParentHash());
    assertEquals(expected.getTags().getHash(), server.getTags().getHash());
    assertEquals(aggregationHash(server.getTags(), server.getHash()), server.getAggregationHash());
    assertTrue(server.getAggregationHash() != expected.getAggregationHash());
  }

  @Test
  void serverPointWithoutRouteIsSubmittedUnchanged() {
    DefaultPathwayContext pathway = new DefaultPathwayContext(timeSource, null);
    AgentSpan span = spanWith(pathway);
    StatsPoint expected = immediateServerPoint();

    dataStreams.setCheckpoint(span, forHttpServer());
    dataStreams.submitHttpServerCheckpoint(span, "GET", null);

    assertEquals(1, submitted.size());
    StatsPoint server = submitted.get(0);
    assertNull(server.getTags().getHttpRoute());
    assertEquals(expected.getTags(), server.getTags());
    assertEquals(expected.getHash(), server.getHash());
    assertEquals(expected.getAggregationHash(), server.getAggregationHash());
  }

  @Test
  void submittingWithoutAHeldPointDoesNothing() {
    AgentSpan span = spanWith(new DefaultPathwayContext(timeSource, null));

    dataStreams.submitHttpServerCheckpoint(span, "GET", "/orders/{id}");

    assertTrue(submitted.isEmpty());
  }

  @Test
  void childSpanSharingThePathwayDoesNotSubmitTheServerPoint() {
    DefaultPathwayContext pathway = new DefaultPathwayContext(timeSource, null);
    AgentSpan server = spanWith(pathway);
    AgentSpan controller = spanWith(pathway);

    dataStreams.setCheckpoint(server, forHttpServer());
    dataStreams.submitHttpServerCheckpoint(controller, "GET", null);
    assertTrue(submitted.isEmpty());

    dataStreams.submitHttpServerCheckpoint(server, "GET", "/orders/{id}");
    assertEquals(1, submitted.size());
    assertEquals("http_route:GET /orders/{id}", submitted.get(0).getTags().getHttpRoute());
  }

  @Test
  void clientPointIsSubmittedAtOnce() {
    AgentSpan span = spanWith(new DefaultPathwayContext(timeSource, null));

    dataStreams.setCheckpoint(span, forHttpClient());

    assertEquals(1, submitted.size());
    assertNull(submitted.get(0).getTags().getHttpRoute());
  }

  @Test
  void secondServerCheckpointSubmitsTheFirstWithoutRoute() {
    DefaultPathwayContext pathway = new DefaultPathwayContext(timeSource, null);
    AgentSpan span = spanWith(pathway);

    dataStreams.setCheckpoint(span, forHttpServer());
    dataStreams.setCheckpoint(span, forHttpServer());
    assertEquals(1, submitted.size());
    assertNull(submitted.get(0).getTags().getHttpRoute());

    dataStreams.submitHttpServerCheckpoint(span, "POST", "/orders");
    assertEquals(2, submitted.size());
    assertEquals("http_route:POST /orders", submitted.get(1).getTags().getHttpRoute());
  }

  @Test
  void routesBeyondTheCapAreReportedAsOther() {
    for (int i = 0; i < HttpRouteTags.MAX_ROUTES + 2; i++) {
      AgentSpan span = spanWith(new DefaultPathwayContext(timeSource, null));
      dataStreams.setCheckpoint(span, forHttpServer());
      dataStreams.submitHttpServerCheckpoint(span, "GET", "/route" + i);
    }
    AgentSpan span = spanWith(new DefaultPathwayContext(timeSource, null));
    dataStreams.setCheckpoint(span, forHttpServer());
    dataStreams.submitHttpServerCheckpoint(span, "GET", "/route0");

    assertEquals(HttpRouteTags.MAX_ROUTES + 3, submitted.size());
    for (int i = 0; i < HttpRouteTags.MAX_ROUTES; i++) {
      assertEquals("http_route:GET /route" + i, submitted.get(i).getTags().getHttpRoute());
    }
    assertEquals(
        "http_route:other", submitted.get(HttpRouteTags.MAX_ROUTES).getTags().getHttpRoute());
    assertEquals(
        "http_route:other", submitted.get(HttpRouteTags.MAX_ROUTES + 1).getTags().getHttpRoute());
    assertEquals(
        "http_route:GET /route0",
        submitted.get(HttpRouteTags.MAX_ROUTES + 2).getTags().getHttpRoute());
  }

  @Test
  void routeTagsAreCachedPerValueAndRebuiltWhenTheBaseTagsChange() {
    HttpRouteTags routes = new HttpRouteTags(2);
    DataStreamsTags base = DataStreamsTags.create("http", null);
    DataStreamsTags otherBase = DataStreamsTags.create("http", OUTBOUND);

    assertEquals("GET /a", routes.value("GET", "/a"));
    assertEquals("/b", routes.value(null, "/b"));
    assertEquals(HttpRouteTags.OTHER, routes.value("GET", "/c"));
    assertEquals("GET /a", routes.value("GET", "/a"));

    DataStreamsTags routed = routes.tags(base, "GET /a");
    assertSame(routed, routes.tags(base, "GET /a"));
    assertEquals(otherBase.getHash(), routes.tags(otherBase, "GET /a").getHash());
  }
}
