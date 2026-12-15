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

  /** Returns the point saved by {@link #saveStats} and clears it, so each point is sent once. */
  StatsPoint takeSavedStats();

  String encode() throws IOException;
}
