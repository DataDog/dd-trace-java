package datadog.trace.instrumentation.kafka_connect;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.connect.runtime.TopicStatus;
import org.apache.kafka.connect.storage.MemoryStatusBackingStore;

public class TopicStatusRelayStore extends MemoryStatusBackingStore {
  private final KafkaProducer<String, String> producer;
  private final String topic;
  private final AtomicInteger sent = new AtomicInteger();

  public TopicStatusRelayStore(String bootstrapServers, String topic) {
    Properties props = new Properties();
    props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    this.producer = new KafkaProducer<>(props);
    this.topic = topic;
  }

  @Override
  public void put(TopicStatus status) {
    producer.send(new ProducerRecord<>(topic, status.connector(), status.topic()));
    sent.incrementAndGet();
    super.put(status);
  }

  public int sent() {
    return sent.get();
  }

  public void close() {
    producer.close();
  }
}
