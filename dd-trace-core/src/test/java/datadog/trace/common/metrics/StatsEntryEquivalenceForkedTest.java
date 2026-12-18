package datadog.trace.common.metrics;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.api.config.TraceInstrumentationConfig;
import datadog.trace.api.config.TracerConfig;
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDCoreJavaSpecification;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * A {@link StatsEntry}, expanded on the aggregator thread, gives exactly the {@link SpanSnapshot}
 * the finishing thread builds from the span, derived tags included: so the aggregate keys can't
 * differ between the two paths.
 */
@WithConfig(key = TracerConfig.TRACE_DENSE_TAGS_ENABLED, value = "true")
@WithConfig(key = TracerConfig.TRACE_PEER_SERVICE_DEFAULTS_ENABLED, value = "true")
@WithConfig(key = TracerConfig.TRACE_PEER_SERVICE_MAPPING, value = "orders-db:orders-renamed")
@WithConfig(key = TraceInstrumentationConfig.TRACE_RESOURCE_RENAMING_ENABLED, value = "true")
@WithConfig(key = GeneralConfig.SERVICE_NAME, value = "checkout")
class StatsEntryEquivalenceForkedTest extends DDCoreJavaSpecification {

  @Test
  void clientDatabaseSpan() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_CLIENT);
      span.setTag(Tags.COMPONENT, "java-jdbc");
      span.setTag(Tags.DB_INSTANCE, "orders-db");
      span.setTag(Tags.PEER_HOSTNAME, "db-host");
    });
  }

  @Test
  void clientSpanWithExplicitPeerService() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_CLIENT);
      span.setTag(Tags.DB_INSTANCE, "orders-db");
      span.setTag(Tags.PEER_SERVICE, "explicit");
    });
  }

  @Test
  void producerSpanWithHostOnly() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_PRODUCER);
      span.setTag(Tags.PEER_HOSTNAME, "broker-1");
    });
  }

  @Test
  void serverHttpSpan() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_SERVER);
      span.setTag(Tags.HTTP_METHOD, "GET");
      span.setTag(Tags.HTTP_URL, "http://shop/users/123/orders");
      span.setTag(Tags.HTTP_STATUS, 200);
    });
  }

  @Test
  void serverHttpSpanWithRoute() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_SERVER);
      span.setTag(Tags.HTTP_METHOD, "POST");
      span.setTag(Tags.HTTP_ROUTE, "/users/{id}");
      span.setTag(Tags.HTTP_URL, "http://shop/users/123");
    });
  }

  @Test
  void internalSpanOfAnotherService() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, "internal");
      span.setServiceName("worker", "test");
    });
  }

  @Test
  void grpcSpan() {
    check(span -> {
      span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_CLIENT);
      span.setSpanType("rpc");
      span.setTag(InstrumentationTags.GRPC_STATUS_CODE, "0");
      span.setTag(Tags.PEER_HOSTNAME, "grpc-host");
    });
  }

  @Test
  void theDerivedValuesAreReallyThere() {
    SpanSnapshot client =
        check(span -> {
          span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_CLIENT);
          span.setTag(Tags.DB_INSTANCE, "orders-db");
        });
    assertTrue(
        Arrays.asList(client.peerTagValues).contains("orders-renamed"),
        Arrays.toString(client.peerTagValues));
    SpanSnapshot server =
        check(span -> {
          span.setTag(Tags.SPAN_KIND, Tags.SPAN_KIND_SERVER);
          span.setTag(Tags.HTTP_METHOD, "GET");
          span.setTag(Tags.HTTP_URL, "http://shop/users/123/orders");
        });
    assertNotNull(server.httpEndpoint);
  }

  private SpanSnapshot check(Consumer<DDSpan> tags) {
    ClientStatsAggregator aggregator = aggregator();
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).derivedTags(true).build();
    DDSpan span = (DDSpan) tracer.buildSpan("test", "op").withResourceName("res").start();
    tags.accept(span);
    // capture first: building the inline snapshot runs the formulas on the span and stores them
    StatsEntry entry = aggregator.entryFor(span);
    SpanSnapshot inline = aggregator.snapshotInline(span);
    SpanSnapshot expanded = new SpanSnapshot();
    aggregator.expand(entry, expanded);
    span.finish();
    assertEquals(describe(inline), describe(expanded));
    return expanded;
  }

  private static ClientStatsAggregator aggregator() {
    DDAgentFeaturesDiscovery features = mock(DDAgentFeaturesDiscovery.class);
    when(features.supportsMetrics()).thenReturn(true);
    when(features.peerTags())
        .thenReturn(
            new HashSet<>(
                Arrays.asList(
                    Tags.PEER_SERVICE, Tags.DB_INSTANCE, Tags.PEER_HOSTNAME, "_dd.base_service")));
    when(features.state()).thenReturn("state-1");
    return new ClientStatsAggregator(
        Collections.<String>emptySet(),
        features,
        mock(HealthMetrics.class),
        mock(Sink.class),
        mock(MetricWriter.class),
        16,
        64,
        10,
        SECONDS,
        true);
  }

  /**
   * The snapshot's fields as text, with an all-null value array and its schema treated as absent,
   * which is how the aggregate table canonicalizes them.
   */
  private static String describe(SpanSnapshot snapshot) {
    List<String> out = new ArrayList<>();
    String[] peers = trim(snapshot.peerTagValues, snapshot.peerTagSchema);
    for (Field field : SpanSnapshot.class.getDeclaredFields()) {
      if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
        continue;
      }
      field.setAccessible(true);
      Object value;
      try {
        value = field.get(snapshot);
      } catch (IllegalAccessException e) {
        throw new AssertionError(e);
      }
      switch (field.getName()) {
        case "peerTagSchema":
          value = peers == null ? null : Arrays.toString(((PeerTagSchema) value).names);
          break;
        case "peerTagValues":
          value = peers == null ? null : Arrays.toString(peers);
          break;
        case "additionalTagValues":
          value = allNull((String[]) value) ? null : Arrays.toString((String[]) value);
          break;
        default:
          value = value == null ? null : value.toString();
      }
      out.add(field.getName() + "=" + value);
    }
    return String.join("\n", out);
  }

  private static String[] trim(String[] values, PeerTagSchema schema) {
    if (values == null || schema == null) {
      return null;
    }
    String[] trimmed = Arrays.copyOf(values, schema.size());
    return allNull(trimmed) ? null : trimmed;
  }

  private static boolean allNull(String[] values) {
    if (values == null) {
      return true;
    }
    for (String v : values) {
      if (v != null) {
        return false;
      }
    }
    return true;
  }
}
