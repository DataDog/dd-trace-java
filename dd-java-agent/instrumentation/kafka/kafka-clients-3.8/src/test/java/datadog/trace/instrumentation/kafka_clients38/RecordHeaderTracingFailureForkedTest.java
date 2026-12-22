package datadog.trace.instrumentation.kafka_clients38;

import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE_EXTRACT;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.CONSUMER_DECORATE;
import static datadog.trace.instrumentation.kafka_clients38.KafkaDecorator.KAFKA_CONSUME;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

@WithConfig(key = TRACE_PROPAGATION_STYLE_EXTRACT, value = "datadog")
class RecordHeaderTracingFailureForkedTest extends AbstractInstrumentationTest {
  @TableTest({
    "scenario                 | failureType                   ",
    "getter linkage failure   | java.lang.LinkageError        ",
    "missing helper class     | java.lang.NoClassDefFoundError",
    "helper assertion failure | java.lang.AssertionError      "
  })
  void returnsRecordsAndResumesTracingAfterExtractionErrors(Class<? extends Error> failureType)
      throws Exception {
    Error failure = failureType.getConstructor().newInstance();
    AtomicInteger extractions = new AtomicInteger();
    Header failingHeader = failingHeader(failure, extractions::incrementAndGet);
    ConsumerRecord<?, ?> first = record(0, new RecordHeaders().add(failingHeader));
    ConsumerRecord<?, ?> second = record(1, new RecordHeaders().add(failingHeader));
    ConsumerRecord<?, ?> healthy =
        record(
            2,
            new RecordHeaders()
                .add("x-datadog-trace-id", "123".getBytes(UTF_8))
                .add("x-datadog-parent-id", "456".getBytes(UTF_8))
                .add("x-datadog-sampling-priority", "2".getBytes(UTF_8)));
    TracingIterator iterator = tracingIterator(asList(first, second, healthy).iterator());

    assertSame(first, iterator.next());
    assertSame(second, iterator.next());
    assertEquals(2, extractions.get());
    assertSame(healthy, iterator.next());
    assertFalse(iterator.hasNext());
    writer.waitForTraces(1);
    assertEquals(1, writer.size());
    assertEquals(1, writer.get(0).size());
    DDSpan span = writer.get(0).get(0);
    assertEquals(123L, span.getTraceId().toLong());
    assertEquals(456L, span.getParentId());
  }

  @TableTest({
    "scenario             | failureType                 ",
    "heap exhausted       | java.lang.OutOfMemoryError  ",
    "stack exhausted      | java.lang.StackOverflowError",
    "internal JVM failure | java.lang.InternalError     "
  })
  void propagatesVirtualMachineErrors(Class<? extends VirtualMachineError> failureType)
      throws Exception {
    VirtualMachineError failure = failureType.getConstructor().newInstance();
    Header failingHeader = failingHeader(failure, () -> {});
    List<ConsumerRecord<?, ?>> records = asList(record(0, new RecordHeaders().add(failingHeader)));
    TracingIterator iterator = tracingIterator(records.iterator());

    assertSame(failure, assertThrows(failureType, iterator::next));
  }

  @Test
  void propagatesErrorsFromTheDelegateIterator() {
    LinkageError failure = new LinkageError("Delegate iteration failed");
    TracingIterator iterator =
        tracingIterator(
            new Iterator<ConsumerRecord<?, ?>>() {
              @Override
              public boolean hasNext() {
                return true;
              }

              @Override
              public ConsumerRecord<?, ?> next() {
                throw failure;
              }
            });

    assertSame(failure, assertThrows(LinkageError.class, iterator::next));
  }

  /** A header whose {@code key()} runs {@code onKey} and then throws {@code failure}. */
  private static Header failingHeader(Error failure, Runnable onKey) {
    return new Header() {
      @Override
      public String key() {
        onKey.run();
        throw failure;
      }

      @Override
      public byte[] value() {
        return new byte[] {'a'};
      }
    };
  }

  private static TracingIterator tracingIterator(Iterator<ConsumerRecord<?, ?>> delegate) {
    return new TracingIterator(
        delegate, KAFKA_CONSUME, CONSUMER_DECORATE, "test-group", "test-cluster", "localhost:9092");
  }

  private static ConsumerRecord<?, ?> record(long offset, Headers headers) {
    return new ConsumerRecord<>(
        "orders",
        0,
        offset,
        0,
        TimestampType.NO_TIMESTAMP_TYPE,
        0,
        1,
        null,
        "v",
        headers,
        Optional.empty());
  }
}
