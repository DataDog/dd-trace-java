package datadog.trace.instrumentation.jdbc;

import static datadog.trace.api.datastreams.DataStreamsContext.fromTags;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import test.InMemoryPostgresDriver;

@WithConfig(key = "data.streams.enabled", value = "true")
@WithConfig(key = "data.streams.database.writes.enabled", value = "true")
@WithConfig(key = "trace.db.metadata.fetching.on.connect", value = "false")
class DataStreamsDatabaseWritesForkedTest extends AbstractInstrumentationTest {
  private Connection connection;

  @BeforeEach
  void openDatabase() throws SQLException {
    connection =
        new InMemoryPostgresDriver()
            .connect("jdbc:postgresql://db-1.internal:5432/orders", new Properties());
    try (Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY)");
    }
    dsmWriter.clear();
  }

  @AfterEach
  void closeDatabase() throws SQLException {
    connection.close();
  }

  @Test
  void writesBranchOffTheConsumedMessage() throws Exception {
    AgentDataStreamsMonitoring dataStreams = tracer.getDataStreamsMonitoring();
    AgentSpan span = startSpan("test", "consume");
    long consumed;
    try (ContextScope scope = activateSpan(span)) {
      dataStreams.setCheckpoint(span, fromTags(DataStreamsTags.create("kafka", INBOUND, "orders")));
      consumed = span.spanContext().getPathwayContext().getHash();
      try (PreparedStatement insert =
          connection.prepareStatement("INSERT INTO orders VALUES (?)")) {
        insert.setLong(1, 1);
        insert.executeUpdate();
        insert.setLong(1, 2);
        insert.addBatch();
        insert.setLong(1, 3);
        insert.addBatch();
        insert.executeBatch();
        insert.setLong(1, 3);
        assertThrows(SQLException.class, insert::executeUpdate);
      }
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("UPDATE orders SET id = 4 WHERE id = 3");
        statement.executeQuery("SELECT * FROM orders");
      }
      assertEquals(consumed, span.spanContext().getPathwayContext().getHash());
      dataStreams.setCheckpoint(
          span, fromTags(DataStreamsTags.create("kafka", OUTBOUND, "shipments")));
    } finally {
      span.finish();
    }

    List<StatsGroup> writes = groupsOfType("postgresql");
    assertEquals(1, writes.stream().mapToLong(StatsGroup::getHash).distinct().count());
    StatsGroup write = writes.get(0);
    assertEquals(consumed, write.getParentHash());
    assertTrue(
        write
            .getTags()
            .hasAllTags(
                new String[] {
                  "direction:out", "type:postgresql", "db.host:db-1.internal", "db.name:orders"
                }));
    List<StatsGroup> produced =
        groupsOfType("kafka").stream()
            .filter(group -> "topic:shipments".equals(group.getTags().getTopic()))
            .collect(toList());
    assertEquals(1, produced.size());
    assertEquals(consumed, produced.get(0).getParentHash());

    String writeHash = Long.toUnsignedString(write.getHash());
    blockUntilTracesMatch(traces ->
        3
            == traces.stream()
                .flatMap(List::stream)
                .filter(s -> writeHash.equals(String.valueOf(s.getTag("pathway.hash"))))
                .count());
  }

  private static List<StatsGroup> groupsOfType(String type) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline
        && dsmWriter.getGroups().stream()
            .noneMatch(group -> "topic:shipments".equals(group.getTags().getTopic()))) {
      Thread.sleep(50);
    }
    return dsmWriter.getGroups().stream()
        .filter(group -> ("type:" + type).equals(group.getTags().getType()))
        .collect(toList());
  }
}
