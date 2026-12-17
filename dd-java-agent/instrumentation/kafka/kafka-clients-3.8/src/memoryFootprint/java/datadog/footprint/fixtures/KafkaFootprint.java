package datadog.footprint.fixtures;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.Function;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;

public final class KafkaFootprint {
  public static KafkaProducer<String, String> producer(String broker) {
    Map<String, Object> settings = new HashMap<>();
    settings.put("bootstrap.servers", broker);
    settings.put("acks", "all");
    settings.put("enable.idempotence", "false");
    // Keep callbacks queued until the measurement gate releases.
    settings.put("linger.ms", "90000");
    settings.put("delivery.timeout.ms", "150000");
    settings.put("max.block.ms", "30000");
    return new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer());
  }

  public static Function<Boolean, Future<RecordMetadata>> publisher(
      KafkaProducer<String, String> producer) {
    return held ->
        producer.send(new ProducerRecord<>("footprint", 0, "key", held ? "held" : "normal"));
  }
}
