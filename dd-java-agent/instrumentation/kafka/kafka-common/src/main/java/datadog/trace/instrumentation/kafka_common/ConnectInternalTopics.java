package datadog.trace.instrumentation.kafka_common;

import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.internal.VisibleForTesting;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Kafka Connect and MirrorMaker 2 internal topics, which get no Data Streams checkpoints.
 *
 * <p>These topics hold the worker's own state (connector configs, source offsets, task statuses),
 * not application data. Checkpointing them adds a pathway per connector that nobody needs, and
 * status writes from task threads land under each connector's service name.
 *
 * <p>Connect keeps its state in {@code KafkaBasedLog}s, whose topic names are registered when each
 * log is created: the worker's config, offset and status topics, connector-level offset topics, and
 * the logs MirrorMaker 2 reads. MirrorMaker 2 also writes internal topics through ordinary task
 * producers ({@code mm2-offset-syncs.*.internal}, {@code *.checkpoints.internal}), so those are
 * matched by name. The {@code mm2-*.internal} match also covers the config, offset and status
 * topics of MirrorMaker 2 in dedicated mode. Matching by name only happens once this JVM runs a
 * Connect worker, so other applications keep checkpoints on topics with these names.
 */
public final class ConnectInternalTopics {
  // A worker has three internal topics, plus one per connector with its own offsets topic.
  private static final int MAX_REGISTERED_TOPICS = 1000;

  // The exact record of registered topics. Not a DDCache, which can evict entries.
  private static final Set<String> REGISTERED_TOPICS = ConcurrentHashMap.newKeySet();

  // The name match depends on the topic name only, so it is cached per topic
  private static final DDCache<String, Boolean> NAME_MATCHES = DDCaches.newFixedSizeCache(256);
  private static final Function<String, Boolean> MATCH_NAME =
      ConnectInternalTopics::matchesInternalName;

  private static volatile boolean connectWorkerRunning;

  private ConnectInternalTopics() {}

  /** Marks this JVM as a Kafka Connect worker, which turns on matching internal topics by name. */
  public static void markConnectWorker() {
    if (!connectWorkerRunning) {
      connectWorkerRunning = true;
    }
  }

  /** Registers the topic of a Connect internal log. */
  public static void register(String topic) {
    if (topic == null || topic.isEmpty()) {
      return;
    }
    if (REGISTERED_TOPICS.size() < MAX_REGISTERED_TOPICS) {
      REGISTERED_TOPICS.add(topic);
    }
    markConnectWorker();
  }

  /** Whether DSM should skip checkpoints and backlogs for this topic. */
  public static boolean isInternal(String topic) {
    if (!connectWorkerRunning || topic == null) {
      return false;
    }
    return REGISTERED_TOPICS.contains(topic) || NAME_MATCHES.computeIfAbsent(topic, MATCH_NAME);
  }

  static boolean matchesInternalName(String topic) {
    // Any mm2-*.internal: mm2-offset-syncs.<cluster>.internal, written by MirrorSourceTask, and
    // the mm2-configs/offsets/status.<cluster>.internal topics of MirrorMaker 2 in dedicated mode.
    // Also <cluster>.checkpoints.internal, written by MirrorCheckpointTask. Heartbeats are not
    // internal: MirrorMaker 2 replicates them on purpose.
    return topic.endsWith(".internal")
        && (topic.startsWith("mm2-") || topic.endsWith(".checkpoints.internal"));
  }

  @VisibleForTesting
  static void reset() {
    REGISTERED_TOPICS.clear();
    connectWorkerRunning = false;
  }
}
