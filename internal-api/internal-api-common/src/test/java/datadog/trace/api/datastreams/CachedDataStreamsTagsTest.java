package datadog.trace.api.datastreams;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.util.FNV64Hash.Version.v1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import datadog.trace.api.BaseHash;
import datadog.trace.util.FNV64Hash;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CachedDataStreamsTagsTest {
  private long savedBaseHash;

  @BeforeEach
  void saveBaseHash() {
    savedBaseHash = BaseHash.getBaseHash();
  }

  @AfterEach
  void restoreBaseHash() {
    BaseHash.updateBaseHash(savedBaseHash);
  }

  /**
   * Node hash of an edge: base hash, then the override if any, then direction and type.
   */
  private static long edgeHash(long baseHash, String serviceName, String direction, String type) {
    long hash = baseHash;
    if (serviceName != null) {
      hash = FNV64Hash.continueHash(hash, serviceName, v1);
    }
    hash = FNV64Hash.continueHash(hash, "direction:" + direction, v1);
    return FNV64Hash.continueHash(hash, "type:" + type, v1);
  }

  @Test
  void hashesFromTheCurrentBaseHash() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", OUTBOUND);

    DataStreamsTags tags = cached.get(null);

    assertEquals(edgeHash(42, null, "out", "http"), tags.getHash());
    assertEquals(OUTBOUND, tags.getDirectionValue());
  }

  @Test
  void reusesTagsWhileBaseHashIsUnchanged() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", INBOUND);

    assertSame(cached.get(null), cached.get(null));
  }

  @Test
  void rebuildsTagsWhenBaseHashChanges() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("grpc", INBOUND);
    DataStreamsTags before = cached.get(null);

    BaseHash.updateBaseHash(43);
    DataStreamsTags after = cached.get(null);

    assertNotEquals(before.getHash(), after.getHash());
    assertEquals(edgeHash(43, null, "in", "grpc"), after.getHash());
    assertSame(after, cached.get(null));
  }

  @Test
  void appliesServiceNameOverride() {
    BaseHash.updateBaseHash(42);
    CachedDataStreamsTags cached = new CachedDataStreamsTags("http", INBOUND);
    DataStreamsTags shared = cached.get(null);

    DataStreamsTags connector = cached.get("connector");

    assertEquals(edgeHash(42, "connector", "in", "http"), connector.getHash());
    assertNotEquals(shared.getHash(), connector.getHash());
    // tags built for an override never replace the shared tags
    assertSame(shared, cached.get(null));
  }
}
