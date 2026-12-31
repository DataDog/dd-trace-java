package datadog.trace.instrumentation.kafka_clients38;

import static datadog.trace.agent.test.utils.TestContextStores.testContextStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.instrumentation.kafka_common.MetadataState;
import org.apache.kafka.clients.Metadata;
import org.junit.jupiter.api.Test;

class KafkaConsumerInstrumentationHelperTest {
  private final ContextStore<Metadata, MetadataState> metadataContextStore =
      testContextStore(Metadata.class, MetadataState.class);

  @Test
  void extractGroupReturnsNullForNullKafkaConsumerInfo() {
    assertNull(KafkaConsumerInstrumentationHelper.extractGroup(null));
  }

  @Test
  void extractGroupReturnsNullWhenConsumerGroupIsNull() {
    KafkaConsumerInfo kafkaConsumerInfo = new KafkaConsumerInfo(null, null, "localhost:9092");
    assertNull(KafkaConsumerInstrumentationHelper.extractGroup(kafkaConsumerInfo));
  }

  @Test
  void extractGroupReturnsConsumerGroupWhenPresent() {
    KafkaConsumerInfo kafkaConsumerInfo =
        new KafkaConsumerInfo("test-group", null, "localhost:9092");
    assertEquals("test-group", KafkaConsumerInstrumentationHelper.extractGroup(kafkaConsumerInfo));
  }

  @Test
  void extractBootstrapServersReturnsNullForNullKafkaConsumerInfo() {
    assertNull(KafkaConsumerInstrumentationHelper.extractBootstrapServers(null));
  }

  @Test
  void extractBootstrapServersReturnsNullWhenBootstrapServersIsNull() {
    KafkaConsumerInfo kafkaConsumerInfo = new KafkaConsumerInfo("test-group", null, null);
    assertNull(KafkaConsumerInstrumentationHelper.extractBootstrapServers(kafkaConsumerInfo));
  }

  @Test
  void extractBootstrapServersReturnsValueWhenPresent() {
    KafkaConsumerInfo kafkaConsumerInfo =
        new KafkaConsumerInfo("test-group", null, "localhost:9092");
    assertEquals(
        "localhost:9092",
        KafkaConsumerInstrumentationHelper.extractBootstrapServers(kafkaConsumerInfo)
    );
  }

  @Test
  void extractClusterIdReturnsNullForNullKafkaConsumerInfo() {
    assertNull(KafkaConsumerInstrumentationHelper.extractClusterId(null, metadataContextStore));
  }

  @Test
  void extractClusterIdReturnsNullWhenMetadataIsNull() {
    KafkaConsumerInfo kafkaConsumerInfo =
        new KafkaConsumerInfo("test-group", null, "localhost:9092");
    assertNull(KafkaConsumerInstrumentationHelper.extractClusterId(
        kafkaConsumerInfo,
        metadataContextStore
    ));
  }

  @Test
  void extractClusterIdReturnsNullWhenNoStateForMetadata() {
    Metadata metadata = mock(Metadata.class);
    KafkaConsumerInfo kafkaConsumerInfo =
        new KafkaConsumerInfo("test-group", metadata, "localhost:9092");
    assertNull(KafkaConsumerInstrumentationHelper.extractClusterId(
        kafkaConsumerInfo,
        metadataContextStore
    ));
  }

  @Test
  void extractClusterIdReturnsClusterIdWhenStatePresent() {
    // Let context-store accessors execute when Metadata has been instrumented by another test.
    Metadata metadata = mock(Metadata.class, CALLS_REAL_METHODS);
    KafkaConsumerInfo kafkaConsumerInfo =
        new KafkaConsumerInfo("test-group", metadata, "localhost:9092");
    MetadataState state = new MetadataState();
    state.clusterId = "cluster-1";
    metadataContextStore.put(metadata, state);
    try {
      assertEquals(
          "cluster-1",
          KafkaConsumerInstrumentationHelper.extractClusterId(
              kafkaConsumerInfo,
              metadataContextStore
          )
      );
    } finally {
      metadataContextStore.remove(metadata);
    }
  }
}
