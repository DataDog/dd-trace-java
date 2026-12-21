package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

class RecordHeaderLazyLookupForkedTest extends AbstractInstrumentationTest {
  @Test
  void firstExtractionUsesGettersWithoutMetadataUpdate() {
    UnderAgent.check();
  }

  private static final class UnderAgent {
    static void check() {
      byte[] value = {'a'};
      RecordHeader header =
          new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.wrap(value));
      Map<String, String> seen = new LinkedHashMap<>();
      new TextMapExtractAdapter(false)
          .forEachKey(
              new RecordHeaders().add(header),
              (key, decoded) -> {
                seen.put(key, decoded);
                return true;
              });
      assertNotNull(RecordHeaderAccess.get());
      assertEquals(singletonMap("baggage", "a"), seen);
      // Even the first extraction leaves Kafka's buffers unmaterialized.
      value[0] = 'b';
      assertEquals("b", new String(header.value(), UTF_8));
    }
  }
}
