package datadog.trace.api.datastreams;

public class StatsPoint implements InboxItem {
  private final DataStreamsTags tags;
  private final long hash;
  private final long parentHash;
  private final long aggregationHash;
  private final long timestampNanos;
  private final long pathwayLatencyNano;
  private final long edgeLatencyNano;
  private final long payloadSizeBytes;
  private final String serviceNameOverride;
  private final long transactionId;
  private final String transactionPath;

  public StatsPoint(
      DataStreamsTags tags,
      long hash,
      long parentHash,
      long aggregationHash,
      long timestampNanos,
      long pathwayLatencyNano,
      long edgeLatencyNano,
      long payloadSizeBytes,
      String serviceNameOverride) {
    this(
        tags,
        hash,
        parentHash,
        aggregationHash,
        timestampNanos,
        pathwayLatencyNano,
        edgeLatencyNano,
        payloadSizeBytes,
        serviceNameOverride,
        0,
        null);
  }

  public StatsPoint(
      DataStreamsTags tags,
      long hash,
      long parentHash,
      long aggregationHash,
      long timestampNanos,
      long pathwayLatencyNano,
      long edgeLatencyNano,
      long payloadSizeBytes,
      String serviceNameOverride,
      long transactionId,
      String transactionPath) {
    this.tags = tags;
    this.hash = hash;
    this.parentHash = parentHash;
    this.aggregationHash = aggregationHash;
    this.timestampNanos = timestampNanos;
    this.pathwayLatencyNano = pathwayLatencyNano;
    this.edgeLatencyNano = edgeLatencyNano;
    this.payloadSizeBytes = payloadSizeBytes;
    this.serviceNameOverride = serviceNameOverride;
    this.transactionId = transactionId;
    this.transactionPath = transactionPath;
  }

  public StatsPoint withPayloadSize(long payloadSizeBytes) {
    return new StatsPoint(
        tags,
        hash,
        parentHash,
        aggregationHash,
        timestampNanos,
        pathwayLatencyNano,
        edgeLatencyNano,
        payloadSizeBytes,
        serviceNameOverride,
        transactionId,
        transactionPath);
  }

  public DataStreamsTags getTags() {
    return tags;
  }

  public long getHash() {
    return hash;
  }

  public long getParentHash() {
    return parentHash;
  }

  public long getTimestampNanos() {
    return timestampNanos;
  }

  public long getPathwayLatencyNano() {
    return pathwayLatencyNano;
  }

  public long getEdgeLatencyNano() {
    return edgeLatencyNano;
  }

  public long getPayloadSizeBytes() {
    return payloadSizeBytes;
  }

  public long getAggregationHash() {
    return aggregationHash;
  }

  public String getServiceNameOverride() {
    return serviceNameOverride;
  }

  public long getTransactionId() {
    return transactionId;
  }

  public String getTransactionPath() {
    return transactionPath;
  }

  @Override
  public String toString() {
    return "StatsPoint{"
        + "tags='"
        + tags
        + '\''
        + ", hash="
        + hash
        + ", parentHash="
        + parentHash
        + ", aggregationHash="
        + aggregationHash
        + ", timestampNanos="
        + timestampNanos
        + ", pathwayLatencyNano="
        + pathwayLatencyNano
        + ", edgeLatencyNano="
        + edgeLatencyNano
        + ", payloadSizeBytes="
        + payloadSizeBytes
        + '}';
  }
}
