package datadog.trace.core.datastreams;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.api.datastreams.TransactionInfo;
import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.common.metrics.Sink;
import datadog.trace.core.DDCoreJavaSpecification;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class BusinessTransactionsTest extends DDCoreJavaSpecification {
  private static final String ROUTES = "post /orders/{id}/submit, GET /orders";
  private static final String NAME = "POST /orders/{id}/submit";

  private final ControllableTimeSource timeSource = new ControllableTimeSource();
  private long nextSpanId = 1;

  @BeforeEach
  void useARealisticClock() {
    timeSource.set(1_790_000_000_000_000_000L);
  }

  @Test
  void matchesMethodAndTemplate() {
    BusinessTransactions transactions = BusinessTransactions.parse(ROUTES);
    assertEquals(NAME, transactions.match("POST", "/orders/123/submit"));
    assertEquals(NAME, transactions.match("post", "/orders/a%2Fb/submit/"));
    assertEquals("GET /orders", transactions.match("GET", "/orders"));
    assertNull(transactions.match("GET", "/orders/123/submit"));
    assertNull(transactions.match("POST", "/orders//submit"));
    assertNull(transactions.match("POST", "/orders/123/submit/extra"));
    assertNull(transactions.match("POST", "/orders/123"));
    assertNull(transactions.match(null, "/orders"));
    assertNull(transactions.match("GET", null));
  }

  @Test
  void invalidEntriesAreIgnored() {
    assertTrue(BusinessTransactions.parse(null).isEmpty());
    assertTrue(BusinessTransactions.parse(" ").isEmpty());
    assertTrue(BusinessTransactions.parse("/orders,POST orders,POST").isEmpty());
    assertTrue(BusinessTransactions.parse("POST /a b,,").isEmpty());
    assertEquals("GET /a", BusinessTransactions.parse("GET   /a ,").match("GET", "/a"));
    BusinessTransactions transactions = BusinessTransactions.parse("nope,GET /ok");
    assertFalse(transactions.isEmpty());
    assertEquals("GET /ok", transactions.match("GET", "/ok"));
  }

  @Test
  void everyIdOfARouteSharesOneRootHash() {
    Service orders = new Service(ROUTES);
    StatsPoint first = orders.request(null, "POST", "/orders/1/submit").root();
    StatsPoint second = orders.request(null, "POST", "/orders/2/submit").root();

    assertEquals(first.getHash(), second.getHash());
    assertEquals(0, first.getParentHash());
    assertEquals("business_transaction:" + NAME, first.getTags().getBusinessTransaction());
    assertNotEquals(first.getTransactionId(), second.getTransactionId());
    assertEquals("/orders/1/submit", first.getTransactionPath());
    assertEquals("/orders/2/submit", second.getTransactionPath());
  }

  @Test
  void untrackedRequestsKeepTheirHashes() {
    Request plain = new Service(null).request(null, "GET", "/orders/1");
    Request untracked = new Service(ROUTES).request(null, "GET", "/orders/1");
    Request tracked = new Service(ROUTES).request(null, "POST", "/orders/1/submit");

    for (Request request : Arrays.asList(plain, untracked, tracked)) {
      request.checkpoint(OUTBOUND, "kafka", "orders");
      assertEquals(2, request.points.size());
    }
    for (int i = 0; i < 2; i++) {
      assertEquals(plain.points.get(i).getHash(), untracked.points.get(i).getHash());
      assertEquals(
          plain.points.get(i).getAggregationHash(), untracked.points.get(i).getAggregationHash());
      assertEquals(0, untracked.points.get(i).getTransactionId());
      assertNotEquals(plain.points.get(i).getHash(), tracked.points.get(i).getHash());
    }
    assertEquals(tracked.root().getHash(), tracked.points.get(1).getParentHash());
  }

  @Test
  void aTrackedRequestRestartsThePathwayAndItsClock() throws Exception {
    Request gateway = new Service(null).request(null, "POST", "/orders/1/submit");
    timeSource.advance(5_000_000_000L);
    gateway.checkpoint(OUTBOUND, "http", null);

    Request orders = new Service(ROUTES).request(gateway.encode(), "POST", "/orders/1/submit");
    assertEquals(0, orders.root().getParentHash());
    assertEquals(0, orders.root().getPathwayLatencyNano());

    timeSource.advance(2_000_000_000L);
    StatsPoint produce = orders.checkpoint(OUTBOUND, "kafka", "orders");
    assertEquals(2_000_000_000L, produce.getPathwayLatencyNano());

    Request direct = new Service(ROUTES).request(null, "POST", "/orders/9/submit");
    assertEquals(direct.root().getHash(), orders.root().getHash());
  }

  @Test
  void theIdCrossesServicesAndTheOuterTransactionWins() throws Exception {
    Request orders = new Service(ROUTES).request(null, "POST", "/orders/1/submit");
    orders.checkpoint(OUTBOUND, "http", null);
    String header = orders.encode();
    assertEquals(40, header.length(), header);
    assertTrue(header.length() <= DefaultPathwayContext.MAX_ENCODED_LENGTH, header);

    Request inner = new Service(ROUTES).request(header, "POST", "/orders/1/submit");
    assertEquals(1, inner.points.size());
    assertEquals(orders.root().getTransactionId(), inner.root().getTransactionId());
    assertEquals(orders.points.get(1).getHash(), inner.root().getParentHash());
    assertNull(inner.root().getTags().getBusinessTransaction());
    assertNull(inner.root().getTransactionPath());
  }

  @Test
  void aContextWithoutATransactionIsEncodedAsBefore() throws Exception {
    Request request = new Service(ROUTES).request(null, "GET", "/orders/1");
    DefaultPathwayContext decoded =
        DefaultPathwayContext.decode(timeSource, null, request.encode());
    assertEquals(0, decoded.getTransactionId());
    assertEquals(new Service(null).request(null, "GET", "/orders/1").encode(), request.encode());
    assertEquals(28, request.encode().length());
  }

  @Test
  void aRequestWithoutAUrlIsStillReported() {
    Service service = new Service(ROUTES);
    Request request = service.open(null);
    assertEquals(0, request.points.size());
    service.monitoring.resolveHttpServerCheckpoint(request.span, null, null);
    assertEquals(1, request.points.size());
    service.monitoring.resolveHttpServerCheckpoint(request.span, "POST", "/orders/1/submit");
    assertEquals(1, request.points.size());
  }

  @Test
  void recordsNameTheTransactionAndEachHop() {
    Request orders = new Service(ROUTES).request(null, "POST", "/orders/1/submit");
    StatsPoint produce = orders.checkpoint(OUTBOUND, "kafka", "orders");

    TransactionInfo start = BusinessTransactions.record(orders.root());
    TransactionInfo hop = BusinessTransactions.record(produce);
    String id = String.format("%016x", orders.root().getTransactionId());
    assertEquals(id + " /orders/1/submit", start.getId());
    assertEquals(id, hop.getId());
    String names = new String(TransactionInfo.getCheckpointIdCacheBytes(), UTF_8);
    assertTrue(names.contains("bt-start:" + NAME), names);
    assertTrue(names.contains("bt-hop:out:kafka:orders"), names);
  }

  @Test
  void addingThePayloadSizeKeepsTheTransaction() {
    StatsPoint start =
        new Service(ROUTES).request(null, "POST", "/orders/1/submit").root().withPayloadSize(42);
    assertEquals(42, start.getPayloadSizeBytes());
    assertNotEquals(0, start.getTransactionId());
    assertEquals("/orders/1/submit", start.getTransactionPath());
  }

  private final class Service {
    final DefaultDataStreamsMonitoring monitoring;
    List<StatsPoint> submitted = new ArrayList<>();

    Service(String routes) {
      TraceConfig traceConfig = mock(TraceConfig.class);
      when(traceConfig.isDataStreamsEnabled()).thenReturn(true);
      monitoring =
          spy(
              new DefaultDataStreamsMonitoring(
                  mock(Sink.class),
                  mock(DDAgentFeaturesDiscovery.class),
                  timeSource,
                  () -> traceConfig,
                  mock(DatastreamsPayloadWriter.class),
                  1_000_000_000L,
                  routes,
                  false));
      doAnswer(
              call -> {
                submitted.add(call.getArgument(0));
                return null;
              })
          .when(monitoring)
          .add(any(StatsPoint.class));
    }

    Request open(String header) {
      try {
        DefaultPathwayContext context =
            header == null
                ? new DefaultPathwayContext(timeSource, null)
                : DefaultPathwayContext.decode(timeSource, null, header);
        Request request = new Request(this, context);
        monitoring.setCheckpoint(request.span, DataStreamsContext.forHttpServer());
        return request;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    Request request(String header, String method, String path) {
      Request request = open(header);
      monitoring.resolveHttpServerCheckpoint(request.span, method, path);
      return request;
    }
  }

  private final class Request {
    final Service service;
    final DefaultPathwayContext context;
    final AgentSpan span = mock(AgentSpan.class);
    List<StatsPoint> points;

    Request(Service service, DefaultPathwayContext context) {
      this.service = service;
      this.context = context;
      this.points = service.submitted = new ArrayList<>();
      AgentSpanContext spanContext = mock(AgentSpanContext.class);
      when(spanContext.getPathwayContext()).thenReturn(context);
      when(span.spanContext()).thenReturn(spanContext);
      when(span.getSpanId()).thenReturn(nextSpanId++);
    }

    StatsPoint root() {
      return points.get(0);
    }

    StatsPoint checkpoint(DataStreamsTags.Direction direction, String type, String topic) {
      service.monitoring.setCheckpoint(
          span, DataStreamsContext.fromTags(DataStreamsTags.create(type, direction, topic)));
      return points.get(points.size() - 1);
    }

    String encode() throws Exception {
      return context.encode();
    }
  }
}
