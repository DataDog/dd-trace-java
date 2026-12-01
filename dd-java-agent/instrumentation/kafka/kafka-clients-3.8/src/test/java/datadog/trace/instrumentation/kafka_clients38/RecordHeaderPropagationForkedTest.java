package datadog.trace.instrumentation.kafka_clients38;

import static datadog.trace.api.config.TracerConfig.HEADER_TAGS;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE_EXTRACT;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.CONSUMER_DECORATE;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.KAFKA_CONSUME;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import datadog.trace.core.DDSpanLink;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.tabletest.junit.TableTest;

@WithConfig(
    key = TRACE_PROPAGATION_STYLE_EXTRACT,
    value = "datadog,tracecontext,b3multi,b3single,baggage")
@WithConfig(key = HEADER_TAGS, value = "X-Customer:customer.id")
@WithConfig(key = "kafka.time-in-queue.enabled", value = "true")
class RecordHeaderPropagationForkedTest extends AbstractInstrumentationTest {
  @TableTest({
    "Scenario            | Style        | Queue | Tombstone",
    "Datadog             | datadog      | false | false    ",
    "W3C                 | tracecontext | false | false    ",
    "B3 multi            | b3multi      | false | false    ",
    "B3 single           | b3single     | false | false    ",
    "conflicting parents | conflict     | false | false    ",
    "broker span         | datadog      | true  | false    ",
    "tombstone           | datadog      | false | true     "
  })
  void preservesConsumerSpansAndTags(String style, boolean queue, boolean tombstone)
      throws Exception {
    // The wrapper forces the public-accessor path; the exact RecordHeader uses getter handles.
    RecordHeaders publicHeaders = headers(style, queue, true);
    RecordHeaders bufferedHeaders = headers(style, queue, false);
    consume(publicHeaders, tombstone);
    KafkaMetadataTestHelper.update();
    assertNotNull(RecordHeaderAccess.get());
    consume(bufferedHeaders, tombstone);
    writer.waitForTraces(2);

    List<DDSpan> expected = writer.get(0);
    List<DDSpan> actual = writer.get(1);
    assertEquals(queue ? 2 : 1, expected.size());
    assertEquals(expected.size(), actual.size());
    for (int i = 0; i < expected.size(); i++) {
      DDSpan before = expected.get(i);
      DDSpan after = actual.get(i);
      assertEquals(before.getTraceId(), after.getTraceId());
      int parent = parentIndex(expected, before);
      assertEquals(parent, parentIndex(actual, after));
      if (parent < 0) {
        assertEquals(before.getParentId(), after.getParentId());
      }
      assertEquals(before.getOperationName(), after.getOperationName());
      assertEquals(before.getServiceName(), after.getServiceName());
      assertEquals(before.getResourceName(), after.getResourceName());
      assertEquals(before.getSpanType(), after.getSpanType());
      assertEquals(before.isError(), after.isError());
      assertEquals(before.getSamplingPriority(), after.getSamplingPriority());
      assertEquals(before.getOrigin(), after.getOrigin());
      assertEquals(before.getBaggage(), after.getBaggage());
      assertEquals(DDSpanLink.toTag(before.getLinks()), DDSpanLink.toTag(after.getLinks()));
      assertEquals(new HashMap<>(before.getTags()), new HashMap<>(after.getTags()));
    }
    DDSpan consumer =
        actual.stream()
            .filter(span -> span.getOperationName().toString().equals(KAFKA_CONSUME.toString()))
            .findFirst()
            .orElseThrow(AssertionError::new);
    // When present, the broker span receives the extracted header tags.
    assertTrue(actual.stream().anyMatch(span -> "customer-123".equals(span.getTag("customer.id"))));
    assertEquals("Consume Topic orders", consumer.getResourceName().toString());
    assertEquals(123L, consumer.getTraceId().toLong());
    if (!queue) {
      assertEquals(456L, consumer.getParentId());
    }
    if (style.equals("conflict")) {
      assertFalse(consumer.getLinks().isEmpty());
    }
  }

  private static int parentIndex(List<DDSpan> trace, DDSpan span) {
    for (int i = 0; i < trace.size(); i++) {
      if (trace.get(i).getSpanId() == span.getParentId()) {
        return i;
      }
    }
    return -1;
  }

  private static void consume(RecordHeaders headers, boolean tombstone) {
    ConsumerRecord<?, ?> record =
        new ConsumerRecord<>(
            "orders",
            2,
            42,
            0,
            TimestampType.NO_TIMESTAMP_TYPE,
            0,
            1,
            null,
            tombstone ? null : "v",
            headers,
            Optional.empty());
    Iterator<ConsumerRecord<?, ?>> records =
        new TracingIterator(
            Collections.<ConsumerRecord<?, ?>>singletonList(record).iterator(),
            KAFKA_CONSUME,
            CONSUMER_DECORATE,
            "test-group",
            "test-cluster",
            "localhost:9092");
    records.next();
    assertFalse(records.hasNext());
  }

  private static RecordHeaders headers(String style, boolean queue, boolean publicAccessors) {
    Map<String, String> propagation = new LinkedHashMap<>();
    if (style.equals("datadog") || style.equals("conflict")) {
      propagation.put("x-datadog-trace-id", "123");
      propagation.put("x-datadog-parent-id", "456");
      propagation.put("x-datadog-sampling-priority", "2");
      propagation.put("x-datadog-origin", "synthetics");
      propagation.put("x-datadog-tags", "_dd.p.dm=-4");
    }
    if (style.equals("tracecontext") || style.equals("conflict")) {
      propagation.put(
          "traceparent",
          style.equals("conflict")
              ? "00-00000000000000000000000000000315-0000000000000321-01"
              : "00-0000000000000000000000000000007b-00000000000001c8-01");
      propagation.put("tracestate", "dd=s:2;o:synthetics;t.dm:-4,other=value");
    }
    if (style.equals("b3multi")) {
      propagation.put("X-B3-TraceId", "000000000000007b");
      propagation.put("X-B3-SpanId", "00000000000001c8");
      propagation.put("X-B3-Sampled", "1");
    }
    if (style.equals("b3single")) {
      propagation.put("b3", "000000000000007b-00000000000001c8-1");
    }
    propagation.put("X-Customer", "customer-123");
    propagation.put("baggage", "tenant.id=tenant-123");
    propagation.put("content-type", "application/json");
    RecordHeaders headers = new RecordHeaders();
    propagation.forEach((key, value) -> add(headers, key, value.getBytes(UTF_8), publicAccessors));
    add(headers, "ignored-null", null, publicAccessors);
    if (queue) {
      add(
          headers,
          KafkaDecorator.KAFKA_PRODUCED_KEY,
          ByteBuffer.allocate(8).putLong(1_700_000_000_000L).array(),
          publicAccessors);
    }
    return headers;
  }

  private static void add(
      RecordHeaders headers, String key, byte[] value, boolean publicAccessors) {
    RecordHeader header =
        new RecordHeader(
            ByteBuffer.wrap(key.getBytes(UTF_8)), value == null ? null : ByteBuffer.wrap(value));
    headers.add(publicAccessors ? new PublicHeader(header) : header);
  }

  private static final class PublicHeader implements Header {
    private final Header delegate;

    private PublicHeader(Header delegate) {
      this.delegate = delegate;
    }

    @Override
    public String key() {
      return delegate.key();
    }

    @Override
    public byte[] value() {
      return delegate.value();
    }
  }
}
