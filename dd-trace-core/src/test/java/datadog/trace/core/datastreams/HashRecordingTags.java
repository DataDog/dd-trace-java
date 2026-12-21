package datadog.trace.core.datastreams;

import datadog.trace.api.datastreams.DataStreamsTags;

/** Tags that note where their hash is first computed: the thread, and whether it held a monitor. */
final class HashRecordingTags extends DataStreamsTags {
  private final Object monitor;
  volatile Thread firstHashThread;
  volatile boolean firstHashHeldMonitor;

  HashRecordingTags(String type, Direction direction, Object monitor) {
    super(
        null, direction, null, "topic", type, null, null, null, null, null, null, null, null, "0");
    this.monitor = monitor;
  }

  @Override
  public long getHash() {
    if (firstHashThread == null) {
      firstHashThread = Thread.currentThread();
      firstHashHeldMonitor = monitor != null && Thread.holdsLock(monitor);
    }
    return super.getHash();
  }
}
