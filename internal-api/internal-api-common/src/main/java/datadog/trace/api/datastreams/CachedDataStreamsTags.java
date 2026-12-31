package datadog.trace.api.datastreams;

import datadog.trace.api.BaseHash;

/**
 * {@link DataStreamsTags} for edges whose tags never change, such as HTTP client and server
 * checkpoints. The tags are rebuilt whenever the base hash changes (container tags hash from the
 * agent, process tags added at runtime), so their hash always starts from the current base hash.
 *
 * <p>Tags without a service name override are cached and shared. Tags for a checkpoint reported
 * under an override (Kafka Connect tasks) are built for each call.
 */
final class CachedDataStreamsTags {
  private final String type;
  private final DataStreamsTags.Direction direction;
  private volatile Entry entry;

  CachedDataStreamsTags(String type, DataStreamsTags.Direction direction) {
    this.type = type;
    this.direction = direction;
  }

  /**
   * Returns tags built from the current base hash and the given service name override.
   *
   * @param serviceNameOverride the service the checkpoint is reported under, or null for none.
   */
  DataStreamsTags get(String serviceNameOverride) {
    long baseHash = BaseHash.getBaseHash();
    if (serviceNameOverride != null) {
      return DataStreamsTags.createWithBaseHash(type, direction, baseHash, serviceNameOverride);
    }
    Entry current = entry;
    if (current == null || current.baseHash != baseHash) {
      // Each lookup checks the entry against its own base-hash snapshot.
      current = new Entry(
          baseHash,
          DataStreamsTags.createWithBaseHash(type, direction, baseHash, null)
      );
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
