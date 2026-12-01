package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

class RecordHeaderLazyLookupForkedTest extends AbstractInstrumentationTest {
  @Test
  void metadataUpdateInstallsGettersAfterFallbackExtractions() {
    UnderAgent.check();
  }

  private static final class UnderAgent {
    static void check() {
      byte[] firstValue = {'a'};
      RecordHeader first = header(firstValue);
      assertNull(RecordHeaderAccess.get());
      assertTrue(RecordHeaderAccess.needsInitialization());
      assertEquals(Collections.singletonMap("baggage", "a"), extract(first));
      assertNull(RecordHeaderAccess.get());

      // The first extraction used Kafka's accessors and materialized the value.
      firstValue[0] = 'b';
      assertEquals("a", new String(first.value(), UTF_8));

      KafkaMetadataTestHelper.update();
      assertNotNull(RecordHeaderAccess.get());

      byte[] nextValue = {'c'};
      RecordHeader next = header(nextValue);
      assertEquals(Collections.singletonMap("baggage", "c"), extract(next));
      // Subsequent extraction leaves the buffers for Kafka to materialize later.
      nextValue[0] = 'd';
      assertEquals("d", new String(next.value(), UTF_8));

      // Later metadata refreshes keep the installed getter handles.
      RecordHeaderAccess access = RecordHeaderAccess.get();
      KafkaMetadataTestHelper.update();
      assertEquals(access, RecordHeaderAccess.get());
    }

    private static RecordHeader header(byte[] value) {
      return new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.wrap(value));
    }

    private static Map<String, String> extract(RecordHeader header) {
      Map<String, String> seen = new LinkedHashMap<>();
      new TextMapExtractAdapter(false)
          .forEachKey(
              new RecordHeaders(new Header[] {header}),
              (key, value) -> {
                seen.put(key, value);
                return true;
              });
      return seen;
    }
  }
}
