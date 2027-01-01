package datadog.trace.instrumentation.kafka_common;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// StreamingContext holds the KStreams topology information
public class StreamingContext {
  // at max we store each topic 2 times, there are 3 types of topics.
  // each topic may be up to 256bytes in size, which results in:
  // 2 * 3 * 500 * 256 = 750KB in the worst case.
  private static final Integer MAX_TOPICS_PER_TYPE = 500;
  public static final StreamingContext STREAMING_CONTEXT = new StreamingContext();

  private void addAllLimit(Set<String> from, Set<String> to) {
    for (String item : from) {
      if (to.size() > StreamingContext.MAX_TOPICS_PER_TYPE) {
        return;
      }
      to.add(item);
    }
  }

  public void registerTopics(
      Set<String> sourceTopics,
      Set<String> sinkTopics,
      Set<String> internalTopics
  ) {
    addAllLimit(sourceTopics, allSourceTopics);
    addAllLimit(sinkTopics, allSinkTopics);
    addAllLimit(internalTopics, allInternalTopics);
    // a topic that one sub-topology writes and another reads is internal too
    Set<String> newInternalTopics = ConcurrentHashMap.newKeySet();
    for (String sourceTopic : allSourceTopics) {
      if (allSinkTopics.contains(sourceTopic)) {
        newInternalTopics.add(sourceTopic);
      }
    }
    newInternalTopics.addAll(allInternalTopics);

    topologyInternalTopics = newInternalTopics;
  }

  /**
   * Checks if this topic is internal to a streaming topology: a repartition or changelog topic, or
   * a topic that one sub-topology writes and another reads. DSM skips these, since they are an
   * implementation detail of the topology.
   */
  public boolean isInternalTopic(final String topic) {
    return topologyInternalTopics.contains(topic);
  }

  private final Set<String> allSourceTopics = ConcurrentHashMap.newKeySet();
  private final Set<String> allSinkTopics = ConcurrentHashMap.newKeySet();
  private final Set<String> allInternalTopics = ConcurrentHashMap.newKeySet();
  // the topics isInternalTopic matches, recomputed by registerTopics
  private Set<String> topologyInternalTopics = ConcurrentHashMap.newKeySet();
}
