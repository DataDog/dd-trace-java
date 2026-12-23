package datadog.trace.api.datastreams;

import java.util.function.Consumer;

public class NoopPathwayContext implements PathwayContext {
  public static final NoopPathwayContext INSTANCE = new NoopPathwayContext();

  @Override
  public boolean isStarted() {
    return false;
  }

  @Override
  public long getHash() {
    return 0L;
  }

  @Override
  public void setCheckpoint(DataStreamsContext context, Consumer<StatsPoint> pointConsumer) {}

  @Override
  public StatsPoint leafCheckpoint(DataStreamsContext context) {
    return null;
  }

  @Override
  public void saveStats(StatsPoint point) {}

  @Override
  public StatsPoint getSavedStats() {
    return null;
  }

  @Override
  public long getTransactionId() {
    return 0L;
  }

  @Override
  public StatsPoint holdPoint(StatsPoint point, long spanId) {
    return null;
  }

  @Override
  public StatsPoint takeHeldPoint(long spanId) {
    return null;
  }

  @Override
  public StatsPoint getHttpServerPoint() {
    return null;
  }

  @Override
  public StatsPoint startBusinessTransaction(
      StatsPoint request, String name, String path, long id) {
    return request;
  }

  @Override
  public String encode() {
    return null;
  }
}
