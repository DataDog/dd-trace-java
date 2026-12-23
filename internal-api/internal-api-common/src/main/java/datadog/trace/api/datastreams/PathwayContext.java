package datadog.trace.api.datastreams;

import java.io.IOException;
import java.util.function.Consumer;

public interface PathwayContext {
  String PROPAGATION_KEY_BASE64 = "dd-pathway-ctx-base64";
  String DATADOG_KEY = "_datadog";

  boolean isStarted();

  long getHash();

  void setCheckpoint(DataStreamsContext context, Consumer<StatsPoint> pointConsumer);

  StatsPoint leafCheckpoint(DataStreamsContext context);

  void saveStats(StatsPoint point);

  StatsPoint getSavedStats();

  long getTransactionId();

  StatsPoint holdPoint(StatsPoint point, long spanId);

  StatsPoint takeHeldPoint(long spanId);

  StatsPoint getHttpServerPoint();

  StatsPoint startBusinessTransaction(StatsPoint request, String name, String path, long id);

  String encode() throws IOException;
}
