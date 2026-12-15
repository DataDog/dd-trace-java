package datadog.trace.instrumentation.kafka_connect;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.connect.source.SourceRecord;
import org.apache.kafka.connect.source.SourceTask;

/**
 * Hands one produce to another thread from {@link #start}:
 *
 * <ul>
 *   <li>{@code thread}: a thread the task starts, with its own producer, like a sink's commit
 *       coordinator;
 *   <li>{@code pool}: a pool every task shares, which the first task to use it creates;
 *   <li>{@code prestarted}: {@link #prestartedPool}, whose threads started before any task ran;
 *   <li>{@code callback}: a send from the callback of a send on {@link #sharedProducer}, which runs
 *       on that producer's network thread;
 *   <li>{@code thread-callback}: the same, from a thread the task starts, whose name comes from its
 *       thread rather than its context.
 * </ul>
 *
 * <p>The pool and callback modes send with {@link #sharedProducer} and {@link #callbackProducer},
 * which the test creates outside any task.
 */
public class SpawningSourceTask extends SourceTask {
  public static final String BOOTSTRAP_SERVERS = "spawn.bootstrap.servers";
  public static final String TOPIC = "spawn.topic";
  public static final String MODE = "spawn.mode";

  /** For the callback mode: the topic of the send whose callback sends to {@link #TOPIC}. */
  public static final String TRIGGER_TOPIC = "spawn.trigger.topic";

  public static volatile ExecutorService prestartedPool;
  public static volatile Producer<String, String> sharedProducer;
  public static volatile Producer<String, String> callbackProducer;

  private static ExecutorService sharedPool;

  @Override
  public String version() {
    return "test";
  }

  @Override
  public void start(Map<String, String> props) {
    String topic = props.get(TOPIC);
    String mode = props.getOrDefault(MODE, "thread");
    switch (mode) {
      case "pool":
        sharedPool().execute(() -> sharedProducer.send(new ProducerRecord<>(topic, "key", mode)));
        break;
      case "prestarted":
        prestartedPool.execute(() -> sharedProducer.send(new ProducerRecord<>(topic, "key", mode)));
        break;
      case "callback":
        sendFromCallback(props.get(TRIGGER_TOPIC), topic, mode);
        break;
      case "thread-callback":
        new Thread(() -> sendFromCallback(props.get(TRIGGER_TOPIC), topic, mode), "spawned-sender")
            .start();
        break;
      default:
        String bootstrapServers = props.get(BOOTSTRAP_SERVERS);
        new Thread(() -> sendWithOwnProducer(bootstrapServers, topic), "spawned-coordinator")
            .start();
    }
  }

  private static void sendFromCallback(String triggerTopic, String topic, String mode) {
    sharedProducer.send(
        new ProducerRecord<>(triggerTopic, "key", "trigger"),
        (metadata, error) -> callbackProducer.send(new ProducerRecord<>(topic, "key", mode)));
  }

  private static synchronized ExecutorService sharedPool() {
    if (sharedPool == null) {
      sharedPool = Executors.newSingleThreadExecutor();
    }
    return sharedPool;
  }

  public static synchronized void shutdownSharedPool() {
    if (sharedPool != null) {
      sharedPool.shutdownNow();
      sharedPool = null;
    }
  }

  private static void sendWithOwnProducer(String bootstrapServers, String topic) {
    Properties producerProps = new Properties();
    producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    producerProps.put(
        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps)) {
      producer.send(new ProducerRecord<>(topic, "key", "from spawned thread"));
      producer.flush();
    }
  }

  @Override
  public List<SourceRecord> poll() throws InterruptedException {
    Thread.sleep(100);
    return null;
  }

  @Override
  public void stop() {}
}
