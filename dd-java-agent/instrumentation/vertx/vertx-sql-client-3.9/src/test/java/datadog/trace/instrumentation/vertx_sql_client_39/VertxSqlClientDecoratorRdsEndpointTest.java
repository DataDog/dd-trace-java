package datadog.trace.instrumentation.vertx_sql_client_39;

import static datadog.trace.agent.test.utils.TestContextStores.testContextStore;
import static datadog.trace.instrumentation.vertx_sql_client_39.VertxSqlClientDecorator.DECORATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.Pair;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.jdbc.DBInfo;
import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class VertxSqlClientDecoratorRdsEndpointTest extends AbstractInstrumentationTest {
  private static final AtomicInteger QUERY_IDS = new AtomicInteger();

  @TableTest({
      "scenario       | host                                                       | "
      + "identifierTag        | identifier | endpointType",
      "instance       | orders.c9akciq32bzq.us-west-2.rds.amazonaws.com            | "
      + "dbinstanceidentifier | orders     | instance    ",
      "cluster reader | orders.cluster-ro-c9akciq32bzq.us-west-2.rds.amazonaws.com | "
      + "dbclusteridentifier  | orders     | cluster-ro  ",
      "proxy          | orders.proxy-c9akciq32bzq.us-west-2.rds.amazonaws.com      | aws."
      + "rds.identifier   | orders     | proxy       "
  })
  void tagsRdsEndpointFromDbInfo(
      String host,
      String identifierTag,
      String identifier,
      String endpointType
  ) {
    Map<String, Object> tags = decorate(host);

    assertEquals(host, tags.get("peer.hostname"));
    assertEquals(identifier, tags.get(identifierTag));
    assertEquals(endpointType, tags.get("aws.rds.endpoint_type"));
    assertEquals("us-west-2", tags.get("aws.region"));
    for (String other :
        new String[] {"dbinstanceidentifier", "dbclusteridentifier", "aws.rds.identifier"}) {
      if (!other.equals(identifierTag)) {
        assertNull(tags.get(other), other);
      }
    }
  }

  @Test
  void leavesOtherHostsUntagged() {
    Map<String, Object> tags = decorate("db.example.com");

    assertEquals("db.example.com", tags.get("peer.hostname"));
    assertNull(tags.get("aws.rds.endpoint_type"));
    assertNull(tags.get("aws.region"));
  }

  @SuppressWarnings("rawtypes")
  private static Map<String, Object> decorate(String host) {
    DBInfo info = DBInfo.DEFAULT.toBuilder().type("postgresql").host(host).db("orders").build();
    // Each invocation gets its own runtime-store key.
    String query = "SELECT " + QUERY_IDS.incrementAndGet();
    ContextStore<String, Pair> store = testContextStore(String.class, Pair.class);
    store.put(query, Pair.of(info, DBQueryInfo.ofStatement(query)));
    try {
      AgentSpan span = DECORATE.startAndDecorateSpanForStatement(query, store, false);
      try {
        return new HashMap<>(span.getTags());
      } finally {
        span.finish();
      }
    } finally {
      store.remove(query);
    }
  }
}
