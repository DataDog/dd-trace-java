import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.KAFKA_CLIENT_PROPAGATION_DISABLED_TOPICS;
import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.blackholeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.KAFKA_PRODUCED_KEY;
import static datadog.trace.instrumentation.kafka_clients.KafkaDecorator.TIME_IN_QUEUE_ENABLED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.instrumentation.kafka_clients.KafkaProducerInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.util.Iterator;
import java.util.ListIterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.ApiVersions;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.kafka.test.rule.KafkaEmbedded;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.tabletest.junit.TableTest;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
@WithConfig(key = "kafka.time-in-queue.enabled", value = "true")
abstract class KafkaBaggageTest extends AbstractInstrumentationTest {
  private static final int ASYNC_TIMEOUT_SECONDS = 15;
  private static final String TOPIC = "baggage";
  private static final TopicPartition TOPIC_PARTITION = new TopicPartition(TOPIC, 0);
  private static final String USER_KEY = "user.id";
  private static final String BAGGAGE_HEADER = "baggage";
  private static final String VALUE = "abc 123,+/%é";
  // The W3C baggage value used by OpenTelemetry's Kafka UTF-8 header adapter.
  private static final String HEADER = USER_KEY + "=abc%20123%2C+/%25%C3%A9";
  private static KafkaEmbedded broker;

  @BeforeAll
  static void startBroker() throws Exception {
    broker = new EphemeralPortKafkaEmbedded(1, true, 1, TOPIC);
    broker.before();
  }

  @AfterAll
  static void stopBroker() {
    if (broker != null) {
      broker.after();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void baggageReachesConsumerAndDownstreamSend(boolean withParent) throws Exception {
    Map<String, Object> props = KafkaTestUtils.consumerProps("baggage", "false", broker);
    props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    try (KafkaProducer<String, String> producer = producer();
        KafkaConsumer<String, String> consumer =
            new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer())) {
      consumer.assign(singletonList(TOPIC_PARTITION));
      consumer.seekToEnd(singletonList(TOPIC_PARTITION));
      consumer.position(TOPIC_PARTITION);
      Baggage baggage = Baggage.create(singletonMap(USER_KEY, VALUE));
      AgentSpan parent = withParent ? AgentTracer.startSpan("test", "parent") : null;
      Context context = Context.root().with(baggage).with(parent);
      CompletableFuture<String> callbackBaggage = new CompletableFuture<>();
      ProducerRecord<String, String> outbound = new ProducerRecord<>(TOPIC, "source");
      try (ContextScope ignored = context.attach()) {
        producer
            .send(
                outbound,
                (metadata, error) -> {
                  try {
                    assertSame(parent, AgentSpan.current());
                    callbackBaggage.complete(currentUser());
                  } catch (Throwable failure) {
                    callbackBaggage.completeExceptionally(failure);
                  }
                })
            .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertSame(baggage, Baggage.fromContext(Context.current()));
        assertSame(parent, AgentSpan.current());
      } finally {
        if (parent != null) {
          parent.finish();
        }
      }
      assertEquals(VALUE, callbackBaggage.get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
      assertEquals(HEADER, header(outbound));
      assertNull(currentUser());
      AtomicReference<ConsumerRecords<String, String>> batch = new AtomicReference<>();
      new PollingConditions(ASYNC_TIMEOUT_SECONDS)
          .delay(0)
          .eventually(() -> {
            ConsumerRecords<String, String> polled = consumer.poll(100);
            if (!polled.isEmpty()) {
              batch.set(polled);
            }
            assertNotNull(batch.get());
          });
      Iterator<ConsumerRecord<String, String>> records = batch.get().iterator();
      assertTrue(records.hasNext());
      records.next();
      assertEquals(VALUE, currentUser());
      AgentSpan consumed = AgentSpan.current();
      assertNotNull(consumed);
      ProducerRecord<String, String> downstream = new ProducerRecord<>(TOPIC, "downstream");
      producer.send(downstream).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals(HEADER, header(downstream));
      assertSame(consumed, AgentSpan.current());
      assertFalse(records.hasNext());
      assertNull(currentUser());
    }
  }

  @Test
  void inboundBaggageOnlyDoesNotLeakToNextRecord() {
    ConsumerRecord<String, String> first = baggageRecord(0, "first");
    ConsumerRecord<String, String> second = new ConsumerRecord<>(TOPIC, 0, 1, "key", "second");
    ConsumerRecords<String, String> batch =
        new ConsumerRecords<>(singletonMap(TOPIC_PARTITION, asList(first, second)));
    Iterator<ConsumerRecord<String, String>> records = batch.iterator();
    assertSame(first, records.next());
    assertEquals(VALUE, currentUser());
    assertSame(second, records.next());
    assertNull(currentUser());
    assertFalse(records.hasNext());
    assertNull(currentUser());
  }

  @Test
  void reverseIterationKeepsBaggageUntilExhausted() {
    ConsumerRecord<String, String> record = baggageRecord(0, "value");
    ConsumerRecords<String, String> batch =
        new ConsumerRecords<>(singletonMap(TOPIC_PARTITION, singletonList(record)));
    ListIterator<ConsumerRecord<String, String>> records =
        batch.records(TOPIC_PARTITION).listIterator(1);
    assertSame(record, records.previous());
    assertEquals(VALUE, currentUser());
    assertFalse(records.hasPrevious());
    assertNull(currentUser());
  }

  @Test
  void existingTraceHeadersKeepCallerBaggage() throws Exception {
    try (KafkaProducer<String, String> producer = producer();
        ContextScope ignored =
            Context.root().with(Baggage.create(singletonMap(USER_KEY, VALUE))).attach()) {
      ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "existing-trace");
      record
          .headers()
          .add(
              "traceparent",
              "00-00000000000000000000000000000001-0000000000000002-01".getBytes(UTF_8));
      producer.send(record).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals(HEADER, header(record));
    }
  }

  @Test
  @WithConfig(key = KAFKA_CLIENT_PROPAGATION_DISABLED_TOPICS, value = TOPIC)
  void disabledTopicDoesNotInjectOrExtractBaggage() throws Exception {
    assertProduceDoesNotInjectBaggage();
    ConsumerRecord<String, String> record = baggageRecord(0, "value");
    ConsumerRecords<String, String> batch =
        new ConsumerRecords<>(singletonMap(TOPIC_PARTITION, singletonList(record)));
    Iterator<ConsumerRecord<String, String>> records = batch.iterator();
    records.next();
    assertNull(currentUser());
    assertFalse(records.hasNext());
  }

  @Test
  void existingBaggageAndReadOnlyHeadersSurviveResend() throws Exception {
    try (KafkaProducer<String, String> producer = producer()) {
      ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "existing");
      record.headers().add(BAGGAGE_HEADER, HEADER.getBytes(UTF_8));
      for (int send = 0; send < 2; send++) {
        producer.send(record).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals(HEADER, header(record));
        assertNull(currentUser());
      }
    }
  }

  @Test
  @WithConfig(key = "kafka.client.propagation.enabled", value = "false")
  void disabledPropagationDoesNotInjectBaggage() throws Exception {
    assertProduceDoesNotInjectBaggage();
  }

  private static void assertProduceDoesNotInjectBaggage() throws Exception {
    try (KafkaProducer<String, String> producer = producer();
        ContextScope ignored =
            Context.root().with(Baggage.create(singletonMap(USER_KEY, VALUE))).attach()) {
      ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "disabled");
      producer.send(record).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertNull(header(record));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @WithConfig(key = DATA_STREAMS_ENABLED, value = "false")
  void contextPropagationWithDsmDisabledPreservesBaggage(boolean withSpan) {
    Baggage baggage = Baggage.create(singletonMap(USER_KEY, VALUE));
    AgentSpan span = withSpan ? AgentTracer.startSpan("test", "propagation") : null;
    ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "direct");
    try (ContextScope ignored = Context.root().with(baggage).with(span).attach()) {
      injectRecordContext(record);
      assertSame(span, AgentSpan.current());
      assertSame(baggage, Baggage.fromContext(Context.current()));
    } finally {
      if (span != null) {
        span.finish();
      }
    }
    assertEquals(HEADER, header(record));
    assertEquals(
        withSpan && TIME_IN_QUEUE_ENABLED, record.headers().lastHeader(KAFKA_PRODUCED_KEY) != null);
  }

  @Test
  @WithConfig(key = "kafka.client.propagation.enabled", value = "false")
  @WithConfig(key = DATA_STREAMS_ENABLED, value = "true")
  void disabledBaggageOnlyContextSkipsInjection() {
    Baggage baggage = Baggage.create(singletonMap(USER_KEY, VALUE));
    ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "disabled-direct");
    assertNull(baggage.getW3cHeader());
    try (ContextScope ignored = Context.root().with(baggage).attach()) {
      assertNull(AgentSpan.current());
      injectRecordContext(record);
      assertSame(baggage, Baggage.fromContext(Context.current()));
    }
    assertNull(header(record));
    assertNull(record.headers().lastHeader(KAFKA_PRODUCED_KEY));
    assertNull(baggage.getW3cHeader());
  }

  @TableTest({
    "scenario        | blackhole",
    "no-op span      | false    ",
    "black-hole span | true     "
  })
  @WithConfig(key = DATA_STREAMS_ENABLED, value = "false")
  void invalidSpanDoesNotSuppressBaggage(boolean blackhole) {
    AgentSpan span = blackhole ? blackholeSpan() : noopSpan();
    Baggage baggage = Baggage.create(singletonMap(USER_KEY, VALUE));
    ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, "invalid-span");
    assertFalse(span.isValid());
    try (ContextScope ignored = Context.root().with(baggage).with(span).attach()) {
      injectRecordContext(record);
      assertSame(span, AgentSpan.current());
      assertSame(baggage, Baggage.fromContext(Context.current()));
    }
    assertEquals(HEADER, header(record));
    assertNull(record.headers().lastHeader("traceparent"));
    assertEquals(TIME_IN_QUEUE_ENABLED, record.headers().lastHeader(KAFKA_PRODUCED_KEY) != null);
  }

  private static void injectRecordContext(ProducerRecord<String, String> record) {
    // Null metadata is intentional: these cases must skip the DSM lookup, which relies on
    // InstrumentationContext.get being rewritten when advice is applied.
    KafkaProducerInstrumentation.ContextPropagationAdvice.onEnter(new ApiVersions(), null, record);
  }

  private static ConsumerRecord<String, String> baggageRecord(long offset, String value) {
    ConsumerRecord<String, String> record = new ConsumerRecord<>(TOPIC, 0, offset, "key", value);
    record.headers().add(BAGGAGE_HEADER, HEADER.getBytes(UTF_8));
    return record;
  }

  private static KafkaProducer<String, String> producer() {
    return new KafkaProducer<>(
        KafkaTestUtils.producerProps(broker), new StringSerializer(), new StringSerializer());
  }

  private static String header(ProducerRecord<?, ?> record) {
    Header header = record.headers().lastHeader(BAGGAGE_HEADER);
    return header == null ? null : new String(header.value(), UTF_8);
  }

  private static String currentUser() {
    Baggage baggage = Baggage.fromContext(Context.current());
    return baggage == null ? null : baggage.asMap().get(USER_KEY);
  }

  @AfterEach
  void finishIteration() {
    if (InstrumenterConfig.get().isLegacyContextManagerEnabled()) {
      AgentTracer.get().closePrevious(true);
    } else {
      AgentSpan previous = AgentSpan.fromContext(Context.root().swap());
      if (previous != null) {
        previous.finishWithEndToEnd();
      }
    }
  }
}

class KafkaBaggagePropagationForkedTest extends KafkaBaggageTest {}

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class KafkaBaggageSwapPropagationForkedTest extends KafkaBaggageTest {}

@WithConfig(key = "kafka.time-in-queue.enabled", value = "false")
class KafkaBaggageWithoutQueuePropagationForkedTest extends KafkaBaggageTest {}
