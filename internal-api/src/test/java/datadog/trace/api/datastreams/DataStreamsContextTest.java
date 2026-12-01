package datadog.trace.api.datastreams;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.trace.api.BaseHash;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DataStreamsContextTest {

  @BeforeEach
  void clearServiceNameOverride() {
    // expected tags are built with DataStreamsTags.create, which applies the override
    DataStreamsTags.setServiceNameOverride(null);
  }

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
  void testHttpTagsFollowBaseHash() {
    long savedBaseHash = BaseHash.getBaseHash();
    try {
      BaseHash.updateBaseHash(42);
      long clientBefore = DataStreamsContext.forHttpClient().tags().getHash();
      long serverBefore = DataStreamsContext.forHttpServer().tags().getHash();

      BaseHash.updateBaseHash(43);
      DataStreamsTags client = DataStreamsContext.forHttpClient().tags();
      DataStreamsTags server = DataStreamsContext.forHttpServer().tags();

      assertNotEquals(clientBefore, client.getHash());
      assertNotEquals(serverBefore, server.getHash());
      assertEquals(DataStreamsTags.create("http", OUTBOUND).getHash(), client.getHash());
      assertEquals(DataStreamsTags.create("http", INBOUND).getHash(), server.getHash());
    } finally {
      BaseHash.updateBaseHash(savedBaseHash);
    }
  }

  @Test
  void testContextStore() {
    DataStreamsTags tags = DataStreamsTags.EMPTY;

    DataStreamsContext dsmContext = DataStreamsContext.fromTags(tags);
    Context context = dsmContext.storeInto(Context.root());

    assertEquals(dsmContext, DataStreamsContext.fromContext(context));
  }
}
