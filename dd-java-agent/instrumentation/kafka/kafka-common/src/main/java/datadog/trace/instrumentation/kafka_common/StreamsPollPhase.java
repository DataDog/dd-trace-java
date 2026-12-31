package datadog.trace.instrumentation.kafka_common;

import datadog.trace.bootstrap.CallDepthThreadLocalMap;

/**
 * Marks the threads that run the poll phase of a Kafka Streams thread.
 *
 * <p>From Kafka Streams 3.0 on, {@code StreamThread.pollPhase()} reads every record its main
 * consumer polled, to find the last offset of each partition, before it hands the records to the
 * tasks. The kafka-clients record collections must not trace that read: the streams instrumentation
 * already sets the one consume checkpoint, span and transaction for each record.
 */
public final class StreamsPollPhase {
  private StreamsPollPhase() {
  }

  public static void enter() {
    CallDepthThreadLocalMap.incrementCallDepth(StreamsPollPhase.class);
  }

  public static void exit() {
    CallDepthThreadLocalMap.decrementCallDepth(StreamsPollPhase.class);
  }

  /**
   * Whether the current thread is in the poll phase of a Kafka Streams thread.
   */
  public static boolean isActive() {
    return CallDepthThreadLocalMap.getCallDepth(StreamsPollPhase.class) > 0;
  }
}
