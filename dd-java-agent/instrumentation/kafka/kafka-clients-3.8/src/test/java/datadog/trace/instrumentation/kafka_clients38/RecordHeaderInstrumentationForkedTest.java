package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

class RecordHeaderInstrumentationForkedTest extends AbstractInstrumentationTest {
  @Test
  void installsGettersAndReadsSlicesWithoutMaterializing() {
    UnderAgent.checkFetched();
  }

  @Test
  void readsProducedHeadersThroughTheirDecodedFields() {
    UnderAgent.checkProduced();
  }

  @Test
  void readsKafkaMaterializedValuesAndSubclassOverrides() {
    UnderAgent.checkMaterializedAndOverridden();
  }

  @Test
  void handlesNullValuesAndBuffersWithoutAnAccessibleArray() {
    UnderAgent.checkFallbacks();
  }

  @Test
  void materializesKeysWithoutAnAccessibleArrayThroughKafka() {
    UnderAgent.checkKeyFallbacks();
  }

  @Test
  void preservesUnrecognizedKeysAndBase64Decoding() {
    UnderAgent.checkKeyAndEncoding();
  }

  @Test
  void preservesHeaderOrderDuplicatesUtf8AndClassifierTermination() {
    UnderAgent.checkVisitation();
  }

  // Keep first use of RecordHeader after the forked test installs the agent.
  private static final class UnderAgent {
    static {
      KafkaMetadataTestHelper.update();
    }

    static void checkFetched() {
      byte[] keyBytes = "_traceparent_".getBytes(UTF_8);
      ByteBuffer key = ByteBuffer.wrap(keyBytes, 1, keyBytes.length - 2);
      byte[] valueBytes = "_original_".getBytes(UTF_8);
      ByteBuffer value = ByteBuffer.wrap(valueBytes, 1, valueBytes.length - 2).slice();
      RecordHeader header = new RecordHeader(key, value);

      assertNotNull(RecordHeaderAccess.get());
      Map<String, String> seen = extract(header);
      assertSame("traceparent", seen.keySet().iterator().next());
      assertEquals("original", seen.get("traceparent"));
      assertEquals(1, key.position());
      assertEquals(0, value.position());

      // Kafka should materialize the current bytes only when the application reads them.
      keyBytes[1] = 'T';
      valueBytes[1] = 'O';
      assertEquals("Traceparent", header.key());
      assertEquals("Original", new String(header.value(), UTF_8));
    }

    /**
     * A header built from a String and a byte[], as on produce: no buffers, only decoded fields.
     */
    static void checkProduced() {
      String key = new String("traceparent".toCharArray());
      byte[] value = "00-abc-def-01".getBytes(UTF_8);
      RecordHeader header = new RecordHeader(key, value);

      assertNotNull(RecordHeaderAccess.get());
      Map<String, String> seen = extract(header);
      // the decoded key as given, not the known-key constant, which only applies to buffers
      assertSame(key, seen.keySet().iterator().next());
      assertEquals("00-abc-def-01", seen.get("traceparent"));
      assertSame(value, header.value());

      assertFalse(extract(new RecordHeader("baggage", null)).containsKey("baggage"));
    }

    static void checkMaterializedAndOverridden() {
      RecordHeader header =
          new RecordHeader(
              ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.wrap(new byte[] {'a'}));
      header.value()[0] = 'b';
      assertEquals("b", extract(header).get("baggage"));
      assertEquals("transformed", extract(new OverridingHeader()).get("baggage"));
    }

    static void checkFallbacks() {
      ByteBuffer direct = ByteBuffer.allocateDirect(1);
      direct.put((byte) 'a');
      direct.flip();
      RecordHeader directHeader =
          new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), direct);
      RecordHeader readOnlyHeader =
          new RecordHeader(
              ByteBuffer.wrap("baggage".getBytes(UTF_8)),
              ByteBuffer.wrap(new byte[] {'b'}).asReadOnlyBuffer());
      RecordHeader withoutValue =
          new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), null);

      assertEquals("a", extract(directHeader).get("baggage"));
      assertEquals("b", extract(readOnlyHeader).get("baggage"));
      assertFalse(extract(withoutValue).containsKey("baggage"));
    }

    static void checkKeyAndEncoding() {
      RecordHeader header =
          new RecordHeader(
              ByteBuffer.wrap("TraceParent".getBytes(UTF_8)),
              ByteBuffer.wrap("YQ==".getBytes(UTF_8)));
      assertEquals("YQ==", extract(header).get("TraceParent"));
      assertEquals("a", extract(header, true).get("TraceParent"));
      RecordHeader overridingKey =
          new RecordHeader("raw", new byte[] {'a'}) {
            @Override
            public String key() {
              return "overridden-key";
            }
          };
      assertEquals("a", extract(overridingKey).get("overridden-key"));
    }

    static void checkKeyFallbacks() {
      byte[] readOnlyBytes = "baggage".getBytes(UTF_8);
      ByteBuffer direct = ByteBuffer.allocateDirect(readOnlyBytes.length);
      direct.put(readOnlyBytes).flip();
      RecordHeader directHeader = new RecordHeader(direct, ByteBuffer.wrap(new byte[] {'a'}));
      RecordHeader readOnlyHeader =
          new RecordHeader(
              ByteBuffer.wrap(readOnlyBytes).asReadOnlyBuffer(), ByteBuffer.wrap(new byte[] {'b'}));

      assertEquals("a", extract(directHeader).get("baggage"));
      assertEquals("b", extract(readOnlyHeader).get("baggage"));

      // Kafka's public accessor caches these keys before the backing storage can change.
      direct.put(0, (byte) 'B');
      readOnlyBytes[0] = 'B';
      assertEquals("baggage", directHeader.key());
      assertEquals("baggage", readOnlyHeader.key());
    }

    static void checkVisitation() {
      RecordHeaders headers = new RecordHeaders();
      String[] keys = {
        "x-datadog-trace-id",
        "x-datadog-parent-id",
        "x-datadog-sampling-priority",
        "x-datadog-origin",
        "x-datadog-tags",
        "traceparent",
        "tracestate",
        "baggage",
        "dd-pathway-ctx-base64",
        KafkaDecorator.KAFKA_PRODUCED_KEY,
        "content-type",
        "TraceParent",
        "traceparentx",
        "tracepar",
        "non-ascii-key-é✓",
        "traceparent"
      };
      for (String key : keys) {
        headers.add(
            new RecordHeader(
                ByteBuffer.wrap(key.getBytes(UTF_8)),
                ByteBuffer.wrap(new byte[] {(byte) 0xc3, 0x28})));
      }
      headers.add(new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), null));
      headers.add(
          new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.allocate(0)));

      List<String> actual = new ArrayList<>();
      new TextMapExtractAdapter(false)
          .forEachKey(
              headers,
              (key, value) -> {
                actual.add(key + "=" + value);
                return true;
              });
      List<String> expected = new ArrayList<>();
      for (Header header : headers) {
        if (header.value() != null) {
          expected.add(header.key() + "=" + new String(header.value(), UTF_8));
        }
      }
      assertEquals(expected, actual);

      List<String> seen = new ArrayList<>();
      new TextMapExtractAdapter(false)
          .forEachKey(
              headers,
              (key, value) -> {
                seen.add(key);
                return false;
              });
      assertEquals(1, seen.size());
      seen.clear();
      RecordHeaders base64 = new RecordHeaders();
      base64.add(new RecordHeader("invalid", "!".getBytes(UTF_8)));
      base64.add(new RecordHeader("first", "YQ==".getBytes(UTF_8)));
      base64.add(new RecordHeader("second", "Yg==".getBytes(UTF_8)));
      new TextMapExtractAdapter(true)
          .forEachKey(
              base64,
              (key, value) -> {
                seen.add(key + "=" + value);
                return false;
              });
      assertEquals(Arrays.asList("first=a"), seen);
    }

    private static Map<String, String> extract(Header header) {
      return extract(header, false);
    }

    private static Map<String, String> extract(Header header, boolean base64) {
      Map<String, String> seen = new LinkedHashMap<>();
      new TextMapExtractAdapter(base64)
          .forEachKey(
              new RecordHeaders(new Header[] {header}),
              (key, value) -> {
                seen.put(key, value);
                return true;
              });
      return seen;
    }

    private static final class OverridingHeader extends RecordHeader {
      OverridingHeader() {
        super(ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.wrap(new byte[] {'a'}));
      }

      @Override
      public byte[] value() {
        return "transformed".getBytes(UTF_8);
      }
    }
  }
}
