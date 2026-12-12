package datadog.trace.api.datastreams;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.trace.api.BaseHash;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CachedDataStreamsTagsTest {
  private long savedBaseHash;

  @BeforeEach
  void saveBaseHash() {
    savedBaseHash = BaseHash.getBaseHash();
    // expected tags are built with DataStreamsTags.create, which applies the override
    DataStreamsTags.setServiceNameOverride(null);
  }

  @AfterEach
  void restoreBaseHash() {
    BaseHash.updateBaseHash(savedBaseHash);
    DataStreamsTags.setServiceNameOverride(null);
  }

  @Test
  void matchesTagsBuiltDirectly() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", OUTBOUND);

    DataStreamsTags expected = DataStreamsTags.create("http", OUTBOUND);
    DataStreamsTags tags = cached.get();

    assertEquals(expected, tags);
    assertEquals(expected.getHash(), tags.getHash());
    assertEquals(expected.getAggregationHash(), tags.getAggregationHash());
  }

  @Test
  void reusesTagsWhileBaseHashIsUnchanged() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", INBOUND);

    assertSame(cached.get(), cached.get());
  }

  @Test
  void rebuildsTagsWhenBaseHashChanges() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("grpc", INBOUND);
    DataStreamsTags before = cached.get();

    BaseHash.updateBaseHash(43);
    DataStreamsTags after = cached.get();

    assertNotEquals(before.getHash(), after.getHash());
    assertEquals(DataStreamsTags.create("grpc", INBOUND).getHash(), after.getHash());
    assertSame(after, cached.get());
  }

  @Test
  void appliesServiceNameOverride() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", INBOUND);
    long noOverrideHash = cached.get().getHash();

    ThreadLocal<String> serviceName = new ThreadLocal<>();
    DataStreamsTags.setServiceNameOverride(serviceName);
    DataStreamsTags.markServiceNameOverrideUsed();
    serviceName.set("connector");
    DataStreamsTags withOverride = cached.get();

    assertNotEquals(noOverrideHash, withOverride.getHash());
    assertEquals(DataStreamsTags.create("http", INBOUND).getHash(), withOverride.getHash());

    // the shared cached tags are untouched by a thread's override
    serviceName.remove();
    assertEquals(noOverrideHash, cached.get().getHash());
  }

  @Test
  void overrideOnOneThreadDoesNotAffectAnother() throws Exception {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", OUTBOUND);
    long noOverrideHash = cached.get().getHash();

    ThreadLocal<String> serviceName = new ThreadLocal<>();
    DataStreamsTags.setServiceNameOverride(serviceName);
    DataStreamsTags.markServiceNameOverrideUsed();
    long[] overrideThreadHash = new long[1];
    Thread connectorThread =
        new Thread(() -> {
          serviceName.set("connector");
          overrideThreadHash[0] = cached.get().getHash();
        });
    connectorThread.start();
    connectorThread.join();

    assertNotEquals(noOverrideHash, overrideThreadHash[0]);
    assertEquals(noOverrideHash, cached.get().getHash());
  }
}
