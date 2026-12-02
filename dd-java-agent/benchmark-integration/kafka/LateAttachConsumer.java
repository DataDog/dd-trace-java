import java.io.FileWriter;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.LoggerFactory;

/**
 * Consumer for the late-attach benchmark: reads the pre-filled topic in a loop (seeking back to the
 * start at its end) for a fixed time, so an agent attached mid-run meets an already-warm consumer.
 *
 * <p>Writes one CSV row per second of JVM uptime ({@code uptime_ms,records}) to the series file, and
 * one line per event to the events file, both in JVM uptime milliseconds, which is close to the clock
 * {@code -XX:+PrintCompilation} timestamps use:
 *
 * <ul>
 *   <li>{@code agent <ms>}: the tracer's bootstrap classes became visible (the attach landed);
 *   <li>{@code header-access <state> <ms>}: the value of {@code RecordHeaderAccess.access} changed,
 *       for agents that have that class (#13737's buffered-header setup). Other agents never log it.
 * </ul>
 *
 * <p>Per-record work is in {@link #process}, a method of its own, as in an application: under the
 * agent, the tracing iterator and header extraction inline into it, so it is the compiled unit that
 * a later invalidation of that code throws away.
 *
 * <p>Usage: {@code java -cp "kafka/libs/*" LateAttachConsumer.java bootstrap topic seconds
 * metadataMaxAgeMs seriesFile eventsFile}
 */
public class LateAttachConsumer {
  private static final String HEADER_ACCESS_CLASS =
      "datadog.trace.instrumentation.kafka_clients38.RecordHeaderAccess";
  private static final String TRACER_BOOTSTRAP_CLASS =
      "datadog.trace.bootstrap.instrumentation.api.AgentTracer";

  private static long checksum;

  public static void main(String[] args) throws Exception {
    String bootstrap = args[0];
    String topic = args[1];
    long runMillis = Long.parseLong(args[2]) * 1000;
    String metadataMaxAgeMs = args[3];

    Properties props = new Properties();
    props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
    props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
    props.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, metadataMaxAgeMs);
    props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
    props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "500");

    try (PrintWriter series = new PrintWriter(new FileWriter(args[4]));
        PrintWriter events = new PrintWriter(new FileWriter(args[5]));
        KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(props)) {
      // assign, not subscribe: no group, so no rebalances, and the only metadata refreshes are the
      // periodic ones metadata.max.age.ms sets.
      List<TopicPartition> partitions = Collections.singletonList(new TopicPartition(topic, 0));
      consumer.assign(partitions);
      consumer.seekToBeginning(partitions);
      series.println("uptime_ms,records");
      // Through the metadata logger, so its file carries one line that maps log4j's clock (%r)
      // onto JVM uptime.
      LoggerFactory.getLogger("org.apache.kafka.clients.Metadata").debug("uptime-sync " + uptime());

      long start = uptime();
      long nextReport = (start / 1000 + 1) * 1000;
      long interval = 0;
      boolean agentSeen = false;
      Object headerAccess = null;
      while (true) {
        ConsumerRecords<byte[], byte[]> records = consumer.poll(Duration.ofMillis(100));
        if (records.isEmpty()) {
          consumer.seekToBeginning(partitions);
          continue;
        }
        interval += process(records);
        long now = uptime();
        if (now >= nextReport) {
          series.println(nextReport + "," + interval);
          series.flush();
          interval = 0;
          nextReport += 1000;
          if (!agentSeen && loaded(TRACER_BOOTSTRAP_CLASS, null) != null) {
            agentSeen = true;
            event(events, "agent " + now);
          }
          if (agentSeen) {
            Object state = headerAccessState(consumer.getClass().getClassLoader());
            if (state != headerAccess) {
              headerAccess = state;
              event(events, "header-access " + describe(state) + " " + now);
            }
          }
          if (now - start >= runMillis) {
            break;
          }
        }
      }
    }
    System.out.println("checksum " + checksum);
  }

  /** Per-batch work: iterate the records, as an application does, and touch each value. */
  private static long process(ConsumerRecords<byte[], byte[]> records) {
    long count = 0;
    for (ConsumerRecord<byte[], byte[]> record : records) {
      byte[] value = record.value();
      checksum += value == null ? 0 : value.length;
      count++;
    }
    return count;
  }

  private static long uptime() {
    return ManagementFactory.getRuntimeMXBean().getUptime();
  }

  private static void event(PrintWriter events, String line) {
    events.println(line);
    events.flush();
  }

  private static Class<?> loaded(String name, ClassLoader loader) {
    try {
      return Class.forName(name, false, loader);
    } catch (ClassNotFoundException | LinkageError e) {
      return null;
    }
  }

  /** {@code RecordHeaderAccess.access}, or null while that class or its setup is absent. */
  private static Object headerAccessState(ClassLoader loader) {
    Class<?> type = loaded(HEADER_ACCESS_CLASS, loader);
    if (type == null) {
      return null;
    }
    try {
      Field access = type.getDeclaredField("access");
      access.setAccessible(true);
      return access.get(null);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /** AVAILABLE or UNAVAILABLE, by identity against the class's own constants. */
  private static String describe(Object state) {
    if (state == null) {
      return "none";
    }
    for (String name : new String[] {"AVAILABLE", "UNAVAILABLE"}) {
      try {
        Field constant = state.getClass().getDeclaredField(name);
        constant.setAccessible(true);
        if (constant.get(null) == state) {
          return name;
        }
      } catch (ReflectiveOperationException | RuntimeException e) {
        // not a constant of that name
      }
    }
    return "set";
  }

  private LateAttachConsumer() {}
}
