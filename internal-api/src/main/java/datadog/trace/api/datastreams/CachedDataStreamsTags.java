package datadog.trace.api.datastreams;

import datadog.trace.api.BaseHash;

/**
 * Shared {@link DataStreamsTags} for edges whose tags never change, such as HTTP client and server
 * checkpoints. The tags are rebuilt whenever the base hash changes (container tags hash from the
 * agent, process tags added at runtime), so their hash always starts from the current base hash.
 *
 * <p>Checkpoints are reported under the thread's service name override (Kafka Connect tasks), so a
 * thread with an override gets tags built with it on each call. The cached tags, shared by all
 * other threads, never include an override.
 */
public final class CachedDataStreamsTags {
  private final String type;
  private final DataStreamsTags.Direction direction;
  private volatile Entry entry;

  public CachedDataStreamsTags(String type, DataStreamsTags.Direction direction) {
    this.type = type;
    this.direction = direction;
  }

  /** Returns tags built from the current base hash and the thread's service name override. */
  public DataStreamsTags get() {
    if (DataStreamsTags.currentServiceNameOverride() != null) {
      return DataStreamsTags.create(type, direction);
    }
    long baseHash = BaseHash.getBaseHash();
    Entry current = entry;
    if (current == null || current.baseHash != baseHash) {
      // racing threads may each build an entry; they are equivalent, so the last write wins
      current = new Entry(baseHash, DataStreamsTags.createWithBaseHash(type, direction, baseHash));
      entry = current;
    }
    return current.tags;
  }

  private static final class Entry {
    final long baseHash;
    final DataStreamsTags tags;

    Entry(long baseHash, DataStreamsTags tags) {
      this.baseHash = baseHash;
      this.tags = tags;
    }
  }
}
