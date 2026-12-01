package datadog.trace.instrumentation.kafka_clients38;

import org.apache.kafka.clients.Metadata;
import org.apache.kafka.common.internals.ClusterResourceListeners;
import org.apache.kafka.common.message.MetadataResponseData;
import org.apache.kafka.common.requests.MetadataResponse;
import org.apache.kafka.common.utils.internals.LogContext;

final class KafkaMetadataTestHelper {
  private KafkaMetadataTestHelper() {}

  static void update() {
    try (Metadata metadata =
        new Metadata(0, 0, 60_000, new LogContext(), new ClusterResourceListeners())) {
      MetadataResponse response =
          new MetadataResponse(new MetadataResponseData().setClusterId("test-cluster"), (short) 12);
      metadata.updateWithCurrentRequestVersion(response, false, 0);
    }
  }
}
