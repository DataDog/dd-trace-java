package datadog.trace.api.datastreams;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.trace.api.BaseHash;
import org.junit.jupiter.api.Test;

class DataStreamsContextTest {

  @Test
  void testConstructor() {
    DataStreamsTags tags = DataStreamsTags.EMPTY;

    DataStreamsContext dsmContext = DataStreamsContext.fromTags(tags);

    assertEquals(tags, dsmContext.tags());
    assertEquals(0, dsmContext.defaultTimestamp());
    assertEquals(0, dsmContext.payloadSizeBytes());
    assertTrue(dsmContext.sendCheckpoint());

    dsmContext = DataStreamsContext.fromTagsWithoutCheckpoint(tags);

    assertEquals(tags, dsmContext.tags());
    assertEquals(0, dsmContext.defaultTimestamp());
    assertEquals(0, dsmContext.payloadSizeBytes());
    assertFalse(dsmContext.sendCheckpoint());

    long timestamp = 123L;
    long payloadSize = 456L;
    dsmContext = DataStreamsContext.create(tags, timestamp, payloadSize);

    assertEquals(tags, dsmContext.tags());
    assertEquals(timestamp, dsmContext.defaultTimestamp());
    assertEquals(payloadSize, dsmContext.payloadSizeBytes());
    assertTrue(dsmContext.sendCheckpoint());
  }

  @Test
  void testEdgeTagsFollowBaseHash() {
    long savedBaseHash = BaseHash.getBaseHash();
    try {
      BaseHash.updateBaseHash(42);
      long clientBefore = DataStreamsContext.forHttpClient().tags().getHash();
      long serverBefore = DataStreamsContext.forHttpServer().tags().getHash();
      long grpcBefore = DataStreamsContext.forGrpcServer().tags().getHash();

      BaseHash.updateBaseHash(43);
      DataStreamsTags client = DataStreamsContext.forHttpClient().tags();
      DataStreamsTags server = DataStreamsContext.forHttpServer().tags();
      DataStreamsTags grpc = DataStreamsContext.forGrpcServer().tags();

      assertNotEquals(clientBefore, client.getHash());
      assertNotEquals(serverBefore, server.getHash());
      assertNotEquals(grpcBefore, grpc.getHash());
      assertEquals(DataStreamsTags.createWithBaseHash("http", OUTBOUND, 43, null), client);
      assertEquals(DataStreamsTags.createWithBaseHash("http", INBOUND, 43, null), server);
      assertEquals(DataStreamsTags.createWithBaseHash("grpc", INBOUND, 43, null), grpc);
    } finally {
      BaseHash.updateBaseHash(savedBaseHash);
    }
  }

  @Test
  void testEdgeContextsAreShared() {
    assertSame(DataStreamsContext.forHttpClient(), DataStreamsContext.forHttpClient());
    assertSame(DataStreamsContext.forHttpServer(), DataStreamsContext.forHttpServer());
    assertSame(DataStreamsContext.forGrpcServer(), DataStreamsContext.forGrpcServer());
  }

  @Test
  void testOnlyHttpServerCheckpointsAwaitTheRoute() {
    assertTrue(DataStreamsContext.forHttpServer().awaitsHttpRoute());
    assertFalse(DataStreamsContext.forHttpClient().awaitsHttpRoute());
    assertFalse(DataStreamsContext.forGrpcServer().awaitsHttpRoute());
    assertFalse(DataStreamsContext.fromTags(DataStreamsTags.EMPTY).awaitsHttpRoute());
    assertFalse(DataStreamsContext.create(DataStreamsTags.EMPTY, 1, 1).awaitsHttpRoute());
  }

  @Test
  void testTagsForServiceAppliesOverrideToEdgeContextsOnly() {
    DataStreamsContext edge = DataStreamsContext.forHttpServer();
    long baseHash = BaseHash.getBaseHash();
    assertEquals(
        DataStreamsTags.createWithBaseHash("http", INBOUND, baseHash, "connector"),
        edge.tagsForService("connector"));
    assertEquals(edge.tags(), edge.tagsForService(null));

    DataStreamsTags fixed = DataStreamsTags.EMPTY;
    assertSame(fixed, DataStreamsContext.fromTags(fixed).tagsForService("connector"));
  }

  @Test
  void testContextStore() {
    DataStreamsTags tags = DataStreamsTags.EMPTY;

    DataStreamsContext dsmContext = DataStreamsContext.fromTags(tags);
    Context context = dsmContext.storeInto(Context.root());

    assertEquals(dsmContext, DataStreamsContext.fromContext(context));
  }
}
