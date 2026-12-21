package datadog.trace.api.datastreams;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ImplicitContextKeyed;
import javax.annotation.Nonnull;

public class DataStreamsContext implements ImplicitContextKeyed {
  private static final ContextKey<DataStreamsContext> CONTEXT_KEY =
      ContextKey.named("dsm-context-key");
  private static final DataStreamsContext HTTP_CLIENT = forEdge("http", OUTBOUND, false);
  private static final DataStreamsContext HTTP_SERVER = forEdge("http", INBOUND, true);
  private static final DataStreamsContext GRPC_SERVER = forEdge("grpc", INBOUND, false);

  /** Fixed tags, or null when the tags are resolved from {@link #edgeTags}. */
  private final DataStreamsTags tags;

  /** Edge tags resolved when the checkpoint is recorded, or null for fixed tags. */
  private final CachedDataStreamsTags edgeTags;

  final long defaultTimestamp;
  final long payloadSizeBytes;
  final boolean sendCheckpoint;
  private final boolean awaitsHttpRoute;

  public static DataStreamsContext fromContext(Context context) {
    return context.get(CONTEXT_KEY);
  }

  /**
   * Gets default DSM context for HTTP clients. The context is shared; its tags are resolved when
   * the checkpoint is recorded.
   *
   * @return The default DSM context for HTTP clients.
   */
  public static DataStreamsContext forHttpClient() {
    return HTTP_CLIENT;
  }

  /**
   * Gets default DSM context for HTTP servers. The context is shared; its tags are resolved when
   * the checkpoint is recorded. Its stats point is held until the server span finishes, so it can
   * carry the {@code http_route} tag.
   *
   * @return The default DSM context for HTTP servers.
   */
  public static DataStreamsContext forHttpServer() {
    return HTTP_SERVER;
  }

  /**
   * Gets default DSM context for gRPC servers. The context is shared; its tags are resolved when
   * the checkpoint is recorded.
   *
   * @return The default DSM context for gRPC servers.
   */
  public static DataStreamsContext forGrpcServer() {
    return GRPC_SERVER;
  }

  private static DataStreamsContext forEdge(
      String type, DataStreamsTags.Direction direction, boolean awaitsHttpRoute) {
    return new DataStreamsContext(
        null, new CachedDataStreamsTags(type, direction), 0, 0, true, awaitsHttpRoute);
  }

  /**
   * Creates a DSM context.
   *
   * @param tags DataStreamsTags object
   * @return the created context.
   */
  public static DataStreamsContext fromTags(DataStreamsTags tags) {
    return new DataStreamsContext(tags, null, 0, 0, true, false);
  }

  /**
   * Creates a DSM context.
   *
   * @param tags object
   * @param defaultTimestamp unix timestamp to use as a start of the pathway if this is the first
   *     checkpoint in the chain. Zero should be passed if we can't extract the timestamp from the
   *     message / payload itself (for instance: produce operations; http produce / consume etc).
   *     Value will be ignored for checkpoints happening not at the start of the pipeline.
   * @param payloadSizeBytes size of the message (body + headers) in bytes. Zero should be passed if
   *     the size cannot be evaluated.
   * @return the created context.
   */
  public static DataStreamsContext create(
      DataStreamsTags tags, long defaultTimestamp, long payloadSizeBytes) {
    return new DataStreamsContext(tags, null, defaultTimestamp, payloadSizeBytes, true, false);
  }

  public static DataStreamsContext fromTagsWithoutCheckpoint(DataStreamsTags tags) {
    return new DataStreamsContext(tags, null, 0, 0, false, false);
  }

  // That's basically a record for now
  private DataStreamsContext(
      DataStreamsTags tags,
      CachedDataStreamsTags edgeTags,
      long defaultTimestamp,
      long payloadSizeBytes,
      boolean sendCheckpoint,
      boolean awaitsHttpRoute) {
    this.tags = tags;
    this.edgeTags = edgeTags;
    this.defaultTimestamp = defaultTimestamp;
    this.payloadSizeBytes = payloadSizeBytes;
    this.sendCheckpoint = sendCheckpoint;
    this.awaitsHttpRoute = awaitsHttpRoute;
  }

  /** Returns the tags for a checkpoint reported without a service name override. */
  public DataStreamsTags tags() {
    return tagsForService(null);
  }

  /**
   * Returns the tags for a checkpoint reported under the given service name override. Edge contexts
   * build their tags from the current base hash and the override; contexts created from fixed tags
   * return those tags unchanged.
   *
   * @param serviceNameOverride the service the checkpoint is reported under, or null for none.
   */
  public DataStreamsTags tagsForService(String serviceNameOverride) {
    return edgeTags != null ? edgeTags.get(serviceNameOverride) : tags;
  }

  public long defaultTimestamp() {
    return this.defaultTimestamp;
  }

  public long payloadSizeBytes() {
    return this.payloadSizeBytes;
  }

  public boolean sendCheckpoint() {
    return this.sendCheckpoint;
  }

  /**
   * Whether the checkpoint's stats point is held until the HTTP route is known instead of being
   * submitted at once. The pathway hash is still computed when the checkpoint is set.
   */
  public boolean awaitsHttpRoute() {
    return this.awaitsHttpRoute;
  }

  @Override
  public Context storeInto(@Nonnull Context context) {
    return context.with(CONTEXT_KEY, this);
  }
}
