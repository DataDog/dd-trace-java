package datadog.trace.core.datastreams;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.WellKnownTags;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.metrics.EventListener;
import datadog.trace.common.metrics.Sink;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;
import org.msgpack.value.Value;
import org.msgpack.value.ValueFactory;

class MsgPackDatastreamsPayloadWriterTest {

  private static final WellKnownTags TAGS =
      new WellKnownTags("runtimeid", "hostname", "env", "service", "version", "language");
  private static final Supplier<TraceConfig> TRACE_CONFIG = AgentTracer::traceConfig;

  @Test
  void payloadOverTheCapIsDroppedWithoutThrowing() {
    int size = payloadSize();

    CapturingSink tooSmall = new CapturingSink();
    new MsgPackDatastreamsPayloadWriter(tooSmall, TAGS, "1.0", null, TRACE_CONFIG, size - 1)
        .writePayload(Collections.<StatsBucket>emptyList(), null);
    assertTrue(tooSmall.payloads.isEmpty());

    CapturingSink exact = new CapturingSink();
    new MsgPackDatastreamsPayloadWriter(exact, TAGS, "1.0", null, TRACE_CONFIG, size)
        .writePayload(Collections.<StatsBucket>emptyList(), null);
    assertEquals(Collections.singletonList(size), exact.payloads);
  }

  @Test
  void aPayloadAfterADroppedOneIsIntact() {
    byte[] expected = emptyPayloadBytes();

    // one writer, reused as in production, whose cap fits only the empty payload
    CapturingSink sink = new CapturingSink();
    MsgPackDatastreamsPayloadWriter writer =
        new MsgPackDatastreamsPayloadWriter(sink, TAGS, "1.0", null, TRACE_CONFIG, expected.length);
    writer.writePayload(Collections.singletonList(bucketWithGroups(50)), null); // overflows
    assertTrue(sink.payloads.isEmpty());

    writer.writePayload(Collections.<StatsBucket>emptyList(), null);
    assertEquals(1, sink.bytes.size());
    assertArrayEquals(expected, sink.bytes.get(0));
  }

  @Test
  void aPayloadOverflowingPartwayThroughItsBucketsIsDropped() {
    byte[] expected = emptyPayloadBytes();
    int oneGroup = payloadBytes(Collections.singletonList(bucketWithGroups(1))).length;

    // fits the header and the first group, overflows inside writeBucket on a later one
    CapturingSink sink = new CapturingSink();
    MsgPackDatastreamsPayloadWriter writer =
        new MsgPackDatastreamsPayloadWriter(sink, TAGS, "1.0", null, TRACE_CONFIG, oneGroup + 8);
    writer.writePayload(Collections.singletonList(bucketWithGroups(20)), null);
    assertTrue(sink.payloads.isEmpty());

    writer.writePayload(Collections.<StatsBucket>emptyList(), null);
    assertArrayEquals(expected, sink.bytes.get(0));
  }

  @Test
  void aPayloadAfterAFailedWriteIsIntact() {
    byte[] expected = emptyPayloadBytes();

    CapturingSink sink = new CapturingSink();
    MsgPackDatastreamsPayloadWriter writer =
        new MsgPackDatastreamsPayloadWriter(sink, TAGS, "1.0", null, TRACE_CONFIG);
    StatsBucket failing =
        new StatsBucket(0, 10) {
          @Override
          public Collection<StatsGroup> getGroups() {
            throw new IllegalStateException("bucket failed mid-payload");
          }
        };
    assertThrows(
        IllegalStateException.class,
        () -> writer.writePayload(Collections.singletonList(failing), null));

    writer.writePayload(Collections.<StatsBucket>emptyList(), null);
    assertEquals(1, sink.bytes.size());
    assertArrayEquals(expected, sink.bytes.get(0));
  }

  @Test
  void httpEndpointsAreWrittenOnlyWhenABucketHasSome() throws IOException {
    Histograms.register(DDSketchHistograms.FACTORY);
    StatsBucket bucket = bucketWithGroups(1);
    byte[] without = payloadBytes(Collections.singletonList(bucket));
    bucket.addHttpServerCall(
        new HttpServerCall(
            -2, null, "GET", "/orders/{id}", null, (short) 503, true, 0, 250_000_000));
    byte[] with = payloadBytes(Collections.singletonList(bucket));

    assertEquals(-1, new String(without, ISO_8859_1).indexOf("HttpEndpoints"));
    Map<Value, Value> fields = bucketFields(with);
    assertEquals(bucketFields(without).size() + 1, fields.size());
    List<Value> endpoints =
        fields.get(ValueFactory.newString("HttpEndpoints")).asArrayValue().list();
    assertEquals(1, endpoints.size());
    Map<Value, Value> endpoint = endpoints.get(0).asMapValue().map();
    assertEquals(6, endpoint.size());
    assertEquals("18446744073709551614", endpoint.get(ValueFactory.newString("Hash")).toString());
    assertEquals("GET", endpoint.get(ValueFactory.newString("Method")).asStringValue().asString());
    assertEquals(
        "/orders/{id}", endpoint.get(ValueFactory.newString("Route")).asStringValue().asString());
    assertEquals(503, endpoint.get(ValueFactory.newString("StatusCode")).asIntegerValue().asInt());
    assertTrue(endpoint.get(ValueFactory.newString("IsError")).asBooleanValue().getBoolean());
    assertTrue(
        endpoint.get(ValueFactory.newString("Duration")).asBinaryValue().asByteArray().length > 0);
  }

  private static Map<Value, Value> bucketFields(byte[] payload) throws IOException {
    return MessagePack.newDefaultUnpacker(payload)
        .unpackValue()
        .asMapValue()
        .map()
        .get(ValueFactory.newString("Stats"))
        .asArrayValue()
        .get(0)
        .asMapValue()
        .map();
  }

  private static byte[] emptyPayloadBytes() {
    return payloadBytes(Collections.<StatsBucket>emptyList());
  }

  /** The bytes a fresh writer, with the default cap, sends for {@code data}. */
  private static byte[] payloadBytes(List<StatsBucket> data) {
    CapturingSink sink = new CapturingSink();
    new MsgPackDatastreamsPayloadWriter(sink, TAGS, "1.0", null, TRACE_CONFIG)
        .writePayload(data, null);
    assertEquals(1, sink.bytes.size());
    return sink.bytes.get(0);
  }

  /** A bucket with {@code groups} distinct, first-node groups. */
  private static StatsBucket bucketWithGroups(int groups) {
    StatsBucket bucket = new StatsBucket(0, 10);
    for (int i = 1; i <= groups; ++i) {
      bucket.addPoint(new StatsPoint(DataStreamsTags.EMPTY, i, 0, i, 0, 1, 2, 3, null));
    }
    return bucket;
  }

  private static int payloadSize() {
    CapturingSink sink = new CapturingSink();
    new MsgPackDatastreamsPayloadWriter(sink, TAGS, "1.0", null, TRACE_CONFIG)
        .writePayload(Collections.<StatsBucket>emptyList(), null);
    assertEquals(1, sink.payloads.size());
    return sink.payloads.get(0);
  }

  /** Records the size and bytes of each payload it receives. */
  private static final class CapturingSink implements Sink {
    final List<Integer> payloads = new ArrayList<>();
    final List<byte[]> bytes = new ArrayList<>();

    @Override
    public void accept(int messageCount, List<ByteBuffer> chunks) {
      int size = 0;
      for (ByteBuffer chunk : chunks) {
        size += chunk.remaining();
      }
      byte[] payload = new byte[size];
      int at = 0;
      for (ByteBuffer chunk : chunks) {
        int n = chunk.remaining();
        chunk.duplicate().get(payload, at, n);
        at += n;
      }
      payloads.add(size);
      bytes.add(payload);
    }

    @Override
    public void register(EventListener listener) {}
  }
}
