package datadog.trace.api.datastreams;

import java.io.IOException;
import java.util.function.Consumer;

public interface PathwayContext {
  String PROPAGATION_KEY_BASE64 = "dd-pathway-ctx-base64";
  String DATADOG_KEY = "_datadog";

  boolean isStarted();

  long getHash();

  void setCheckpoint(DataStreamsContext context, Consumer<StatsPoint> pointConsumer);

  void saveStats(StatsPoint point);

  StatsPoint getSavedStats();

  /**
   * Holds a stats point for a span until {@link #takeHeldPoint} is called for that span.
   *
   * @return the point held before, which the caller should submit, or null.
   */
  StatsPoint holdPoint(StatsPoint point, long spanId);

  /** Returns and clears the stats point held for the span, or null if there is none. */
  StatsPoint takeHeldPoint(long spanId);

  String encode() throws IOException;
}
