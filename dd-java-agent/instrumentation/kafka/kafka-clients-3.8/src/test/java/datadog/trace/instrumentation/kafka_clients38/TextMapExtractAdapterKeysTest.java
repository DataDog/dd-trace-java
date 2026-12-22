package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.propagation.CarrierKeys;
import datadog.context.propagation.HeaderSchema;
import datadog.context.propagation.TransientValueConsumer;
import datadog.trace.util.AsciiSequence;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.BiConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

class TextMapExtractAdapterKeysTest {
  private static final CarrierKeys TRACE_KEYS =
      CarrierKeys.of("x-datadog-trace-id", "traceparent", "x-custom-header");

  @Test
  void filteredVisitSkipsKeysNothingReads() {
    byte[] appKey = "content-type".getBytes(UTF_8);
    byte[] appValue = "application/json".getBytes(UTF_8);
    RecordHeader appHeader = new RecordHeader(ByteBuffer.wrap(appKey), ByteBuffer.wrap(appValue));
    RecordHeaders headers = new RecordHeaders();
    headers.add(fetched("x-datadog-trace-id", "123"));
    headers.add(appHeader);
    headers.add(fetched("X-Custom-Header", "custom"));
    headers.add(new WrappedHeader("traceparent", "00-abc-def-01"));
    headers.add(new WrappedHeader("x-app-request-id", "r-1"));

    List<String> seen = new ArrayList<>();
    new TextMapExtractAdapter(false)
        .forEachKeyValue(headers, () -> TRACE_KEYS, (key, value) -> seen.add(key + "=" + value));

    assertNotNull(RecordHeaderAccess.get());
    // a fetched key matching a declared name comes back as the (lower-cased) declared name
    assertEquals(
        asList("x-datadog-trace-id=123", "x-custom-header=custom", "traceparent=00-abc-def-01"),
        seen);
    // the skipped fetched header was matched from its bytes: neither its key nor its value was
    // decoded, so they still read through to the buffers
    appKey[0] = 'C';
    appValue[0] = 'A';
    assertEquals("Content-type", appHeader.key());
    assertEquals("Application/json", new String(appHeader.value(), UTF_8));
  }

  @Test
  void filteredVisitDecodesAPrefixMatch() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(fetched("ot-baggage-user", "alice"));
    headers.add(fetched("ot-other", "skipped"));
    List<String> seen = new ArrayList<>();
    new TextMapExtractAdapter(false)
        .forEachKeyValue(
            headers,
            () -> CarrierKeys.builder().prefix("ot-baggage-").build(),
            (key, value) -> seen.add(key + "=" + value));
    assertEquals(singletonList("ot-baggage-user=alice"), seen);
  }

  @Test
  void filteredVisitWithAllKeysVisitsEverything() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(fetched("x-datadog-trace-id", "123"));
    headers.add(fetched("content-type", "application/json"));
    List<String> seen = new ArrayList<>();
    new TextMapExtractAdapter(false)
        .forEachKeyValue(headers, CarrierKeys::all, (key, value) -> seen.add(key));
    assertEquals(asList("x-datadog-trace-id", "content-type"), seen);
  }

  @Test
  void filteredVisitDecodesBase64ValuesOfKeptKeysOnly() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(
        new RecordHeader(
            "traceparent", Base64.getEncoder().encode("00-abc-def-01".getBytes(UTF_8))));
    // not valid Base64, but skipped before decoding
    headers.add(new RecordHeader("content-type", "not base64!".getBytes(UTF_8)));
    List<String> seen = new ArrayList<>();
    new TextMapExtractAdapter(true)
        .forEachKeyValue(headers, () -> TRACE_KEYS, (key, value) -> seen.add(key + "=" + value));
    assertEquals(singletonList("traceparent=00-abc-def-01"), seen);
  }

  /** Records what it's handed: "key=value" for Strings, "key~value" for transient views. */
  static final class Recording implements BiConsumer<String, String>, TransientValueConsumer {
    final List<String> seen = new ArrayList<>();
    final List<Object> views = new ArrayList<>();

    @Override
    public void accept(String key, String value) {
      seen.add(key + "=" + value);
    }

    @Override
    public void acceptTransient(HeaderSchema header, String key, CharSequence value) {
      assertSame(header.headerName, key);
      seen.add(key + "~" + value);
      views.add(value);
    }
  }

  private static final CarrierKeys DATADOG_AND_W3C =
      CarrierKeys.of(
          HeaderSchema.X_DATADOG_TRACE_ID,
          HeaderSchema.X_DATADOG_PARENT_ID,
          HeaderSchema.X_DATADOG_SAMPLING_PRIORITY,
          HeaderSchema.TRACEPARENT);

  @Test
  void parseOnlyValuesAreHandedAsViews() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(fetched("x-datadog-trace-id", "123"));
    headers.add(fetched("traceparent", "00-abc-def-01"));
    headers.add(fetched("x-datadog-sampling-priority", "1"));
    headers.add(new WrappedHeader("x-datadog-parent-id", "456"));
    Recording recording = new Recording();
    new TextMapExtractAdapter(false).forEachKeyValue(headers, () -> DATADOG_AND_W3C, recording);

    assertEquals(
        asList(
            "x-datadog-trace-id~123",
            "traceparent=00-abc-def-01",
            "x-datadog-sampling-priority~1",
            "x-datadog-parent-id=456"),
        recording.seen);
    for (Object view : recording.views) {
      assertTrue(view instanceof AsciiSequence, view.getClass().getName());
    }
  }

  @Test
  void viewsAlsoCoverValuesKafkaAlreadyCopied() {
    RecordHeader header = fetched("x-datadog-parent-id", "456");
    header.value(); // Kafka copies the value into its own array
    RecordHeaders headers = new RecordHeaders();
    headers.add(header);
    Recording recording = new Recording();
    new TextMapExtractAdapter(false).forEachKeyValue(headers, () -> DATADOG_AND_W3C, recording);
    assertEquals(singletonList("x-datadog-parent-id~456"), recording.seen);
  }

  @Test
  void nonAsciiOrMissingParseOnlyValuesAreNotViewed() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(fetched("x-datadog-trace-id", "1\u00e92"));
    headers.add(fetched("x-datadog-parent-id", null));
    Recording recording = new Recording();
    new TextMapExtractAdapter(false).forEachKeyValue(headers, () -> DATADOG_AND_W3C, recording);
    assertEquals(singletonList("x-datadog-trace-id=1\u00e92"), recording.seen);
    assertNull(RecordHeaderAccess.get().asciiValueView(fetched("x-datadog-parent-id", null)));
  }

  @Test
  void noViewsInBase64ModeOrForPlainVisitors() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(
        new RecordHeader("x-datadog-trace-id", Base64.getEncoder().encode("123".getBytes(UTF_8))));
    Recording recording = new Recording();
    new TextMapExtractAdapter(true).forEachKeyValue(headers, () -> DATADOG_AND_W3C, recording);
    assertEquals(singletonList("x-datadog-trace-id=123"), recording.seen);

    RecordHeaders fetchedHeaders = new RecordHeaders();
    fetchedHeaders.add(fetched("x-datadog-trace-id", "123"));
    List<String> plain = new ArrayList<>();
    new TextMapExtractAdapter(false)
        .forEachKeyValue(fetchedHeaders, () -> DATADOG_AND_W3C, (key, value) -> plain.add(value));
    assertEquals(singletonList("123"), plain);
  }

  /** A header as the consumer fetches it: key and value still undecoded in buffers. */
  private static RecordHeader fetched(String key, String value) {
    return new RecordHeader(
        ByteBuffer.wrap(key.getBytes(UTF_8)),
        value == null ? null : ByteBuffer.wrap(value.getBytes(UTF_8)));
  }

  /** Not a RecordHeader, so the adapter reads it through the public accessors. */
  private static final class WrappedHeader implements Header {
    private final String key;
    private final byte[] value;

    WrappedHeader(String key, String value) {
      this.key = key;
      this.value = value.getBytes(UTF_8);
    }

    @Override
    public String key() {
      return key;
    }

    @Override
    public byte[] value() {
      return value;
    }
  }

  /** Byte matching can't find a non-ASCII name, so its key is decoded rather than skipped. */
  @Test
  void filteredVisitKeepsAConfiguredNonAsciiName() {
    RecordHeaders headers = new RecordHeaders();
    headers.add(fetched("x-r\u00e9gion", "eu"));
    headers.add(fetched("content-type", "application/json"));
    List<String> seen = new ArrayList<>();
    new TextMapExtractAdapter(false)
        .forEachKeyValue(
            headers,
            () -> CarrierKeys.of("traceparent", "x-r\u00e9gion"),
            (key, value) -> seen.add(key + "=" + value));
    assertEquals(singletonList("x-r\u00e9gion=eu"), seen);
  }
}
