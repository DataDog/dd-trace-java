import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.metrics.agent.AgentMeter;
import datadog.metrics.api.statsd.StatsDClient;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.metrics.impl.MonitoringImpl;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.datastreams.MockFeaturesDiscovery;
import datadog.trace.agent.test.datastreams.RecordingDatastreamsPayloadWriter;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.api.Pair;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.datastreams.DataStreamsTransactionExtractor;
import datadog.trace.api.sampling.SamplingRule.SpanSamplingRule;
import datadog.trace.api.sampling.SamplingRule.TraceSamplingRule;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.common.metrics.EventListener;
import datadog.trace.common.metrics.Sink;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.core.datastreams.DefaultDataStreamsMonitoring;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.kstream.Produced;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;

/**
 * Kafka Streams 3.x with kafka-clients >= 3.8 (kafka-clients-3.8 instrumentation). The application
 * id is no longer a StreamTask constructor argument, the kafka-clients-3.8 record collections used
 * to escape the unwrapping done by the streams instrumentation, and StreamThread.pollPhase reads
 * every polled record before the tasks get it: both added consume checkpoints.
 */
@WithConfig(key = "data.streams.enabled", value = "true")
class KafkaStreams38DataStreamsForkedTest extends AbstractInstrumentationTest {
  private static final String SOURCE = "dsm38.source";
  private static final String SINK = "dsm38.sink";
  private static final String APPLICATION_ID = "dsm38-application";
  private static final String SINK_GROUP = "dsm38-sender";

  private static final String TRANSACTION_SOURCE = "dsm38.transaction.source";
  private static final String TRANSACTION_SINK = "dsm38.transaction.sink";
  private static final String TRANSACTION_APPLICATION_ID = "dsm38-transaction-application";
  private static final String TRANSACTION_HEADER = "x-transaction-id";
  private static final String TRANSACTION_CHECKPOINT = "kafka-streams-consume";

  private static final RecordingDatastreamsPayloadWriter dataStreamsWriter =
      new RecordingDatastreamsPayloadWriter();
  private static DefaultDataStreamsMonitoring dataStreamsMonitoring;
  private static EmbeddedKafkaBroker embeddedKafka;

  // AbstractInstrumentationTest has no data streams support, so swap in a tracer whose data
  // streams monitoring records the stats groups it flushes.
  @BeforeAll
  static void setUp() {
    // real histograms, to count the checkpoints of each pathway node
    AgentMeter.registerIfAbsent(
        StatsDClient.NO_OP,
        new MonitoringImpl(StatsDClient.NO_OP, 10, SECONDS),
        DDSketchHistograms.FACTORY);
    dataStreamsMonitoring =
        new DefaultDataStreamsMonitoring(
            new NoopSink(),
            new MockFeaturesDiscovery(true),
            SystemTimeSource.INSTANCE,
            new DataStreamsTraceConfig(),
            dataStreamsWriter,
            TimeUnit.MILLISECONDS.toNanos(50));
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .dataStreamsMonitoring(dataStreamsMonitoring)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;

    embeddedKafka =
        new EmbeddedKafkaKraftBroker(1, 1, SOURCE, SINK, TRANSACTION_SOURCE, TRANSACTION_SINK);
    embeddedKafka.afterPropertiesSet();
  }

  @AfterAll
  static void stopBroker() {
    if (embeddedKafka != null) {
      embeddedKafka.destroy();
    }
  }

  @BeforeEach
  void clearDataStreams() {
    dataStreamsWriter.clear();
    dataStreamsMonitoring.clear();
  }

  @Test
  void oneCorrectlyTaggedConsumeCheckpointPerRecordPerStreamsHop(@TempDir Path stateDir)
      throws Exception {
    try (KafkaConsumer<String, String> consumer = newConsumer(SINK_GROUP);
        KafkaStreams streams = startPipeline(SOURCE, SINK, APPLICATION_ID, stateDir);
        KafkaProducer<String, String> producer = newProducer()) {
      consumer.subscribe(Collections.singletonList(SINK));
      // fetch the metadata first, so that every produce checkpoint carries the cluster id
      producer.partitionsFor(SOURCE);

      // several records, so the streams consume of one record cannot chain off another
      for (String value : Arrays.asList("ONE", "TWO", "THREE")) {
        producer.send(new ProducerRecord<>(SOURCE, value));
      }
      producer.flush();
      assertEquals(Arrays.asList("one", "two", "three"), poll(consumer, 3));

      dataStreamsWriter.waitForGroups(4, SECONDS.toMillis(10));
      // give any extra (duplicate) checkpoints a chance to be flushed too
      Thread.sleep(2000);
      List<StatsGroup> groups = pipelineGroups();

      // no checkpoint uses the application id (or nothing) as the topic: no topic/group swap
      for (StatsGroup group : groups) {
        assertNotNull(group.getTags().getTopic(), group::toString);
        assertFalse(has(group, "topic:" + APPLICATION_ID), group::toString);
        assertFalse(has(group, "group:" + SOURCE), group::toString);
      }

      StatsGroup origin = single(groups, "direction:out", "topic:" + SOURCE);
      assertEquals(0, origin.getParentHash());

      // exactly one consume checkpoint for the streams hop, chained to the upstream produce
      StatsGroup streamsConsume = single(groups, "direction:in", "topic:" + SOURCE);
      assertTrue(
          has(streamsConsume, "group:" + APPLICATION_ID, "type:kafka"), streamsConsume::toString);
      assertEquals(origin.getHash(), streamsConsume.getParentHash());

      // the streams produce chains to that consume
      StatsGroup streamsProduce = single(groups, "direction:out", "topic:" + SINK);
      assertEquals(streamsConsume.getHash(), streamsProduce.getParentHash());

      StatsGroup finalConsume = single(groups, "direction:in", "topic:" + SINK);
      assertTrue(has(finalConsume, "group:" + SINK_GROUP), finalConsume::toString);
      assertEquals(streamsProduce.getHash(), finalConsume.getParentHash());

      // the streams consume carries the cluster id, like the plain kafka-clients consume
      assertNotNull(finalConsume.getTags().getKafkaClusterId());
      assertEquals(
          finalConsume.getTags().getKafkaClusterId(), streamsConsume.getTags().getKafkaClusterId());

      assertEquals(4, groups.size(), groups::toString);

      // one checkpoint per record on every node: Kafka Streams 3.x also reads every polled record
      // in StreamThread.pollPhase, which must not add a second checkpoint to the streams consume
      for (StatsGroup node : groups) {
        assertEquals(3, checkpoints(node), node::toString);
      }
    }
  }

  @Test
  void streamsConsumeTracksDataStreamsTransactions(@TempDir Path stateDir) throws Exception {
    try (KafkaStreams streams =
            startPipeline(
                TRANSACTION_SOURCE, TRANSACTION_SINK, TRANSACTION_APPLICATION_ID, stateDir);
        KafkaProducer<String, String> producer = newProducer()) {
      ProducerRecord<String, String> record = new ProducerRecord<>(TRANSACTION_SOURCE, "hello");
      record.headers().add(TRANSACTION_HEADER, "txn-789".getBytes(UTF_8));
      producer.send(record).get();

      // the kafka-clients instrumentation does not trace the records Kafka Streams reads, so the
      // streams consume span is the one that extracts the transaction, and the only one
      blockUntilTracesMatch(traces ->
          transactionSpans(traces).stream()
              .anyMatch(span ->
                  "java-kafka-streams".equals(String.valueOf(span.getTag(Tags.COMPONENT)))));
      List<DDSpan> spans = transactionSpans(writer);
      assertEquals(1, spans.size(), spans::toString);
      DDSpan span = spans.get(0);
      assertEquals("kafka.consume", span.getOperationName().toString());
      assertEquals(TRANSACTION_CHECKPOINT, span.getTag(Tags.DSM_TRANSACTION_CHECKPOINT));
    }
  }

  private static List<DDSpan> transactionSpans(List<List<DDSpan>> traces) {
    return traces.stream()
        .flatMap(List::stream)
        .filter(span -> "txn-789".equals(span.getTag(Tags.DSM_TRANSACTION_ID)))
        .collect(Collectors.toList());
  }

  /** The stats groups of the first test's pipeline, one per pathway node. */
  private static List<StatsGroup> pipelineGroups() {
    List<String> names = Arrays.asList(SOURCE, SINK, APPLICATION_ID, SINK_GROUP);
    // a pathway node can be flushed in several buckets
    Map<List<Long>, StatsGroup> nodes = new LinkedHashMap<>();
    for (StatsGroup group : dataStreamsWriter.getGroups()) {
      // the test class cannot capture bootstrap classes (such as DataStreamsTags) in lambdas
      String topic = group.getTags().getTopic();
      String consumerGroup = group.getTags().getGroup();
      boolean inPipeline =
          names.stream()
              .anyMatch(name ->
                  ("topic:" + name).equals(topic) || ("group:" + name).equals(consumerGroup));
      if (inPipeline) {
        nodes.putIfAbsent(Arrays.asList(group.getHash(), group.getParentHash()), group);
      }
    }
    return new ArrayList<>(nodes.values());
  }

  /** The number of checkpoints of the pathway node of {@code node}, over all flushed buckets. */
  private static long checkpoints(StatsGroup node) {
    double count = 0;
    for (StatsGroup group : dataStreamsWriter.getGroups()) {
      if (group.getHash() == node.getHash() && group.getParentHash() == node.getParentHash()) {
        count += group.getPathwayLatency().getCount();
      }
    }
    return Math.round(count);
  }

  private static boolean has(StatsGroup group, String... tags) {
    return group.getTags().hasAllTags(tags);
  }

  private static StatsGroup single(List<StatsGroup> groups, String... tags) {
    List<StatsGroup> matching =
        groups.stream().filter(group -> has(group, tags)).collect(Collectors.toList());
    assertEquals(1, matching.size(), () -> Arrays.toString(tags) + " in " + groups);
    return matching.get(0);
  }

  private static KafkaStreams startPipeline(
      String source, String sink, String applicationId, Path stateDir) {
    Properties config = new Properties();
    config.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, embeddedKafka.getBrokersAsString());
    config.put(StreamsConfig.APPLICATION_ID_CONFIG, applicationId);
    config.put(StreamsConfig.STATE_DIR_CONFIG, stateDir.toString());
    config.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
    config.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);

    StreamsBuilder builder = new StreamsBuilder();
    builder.<String, String>stream(source)
        .mapValues(value -> value.toLowerCase(Locale.ROOT))
        .to(sink, Produced.with(Serdes.String(), Serdes.String()));
    KafkaStreams streams = new KafkaStreams(builder.build(), config);
    streams.start();
    return streams;
  }

  private static KafkaProducer<String, String> newProducer() {
    Map<String, Object> props = new HashMap<>();
    props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, embeddedKafka.getBrokersAsString());
    return new KafkaProducer<>(props, new StringSerializer(), new StringSerializer());
  }

  private static KafkaConsumer<String, String> newConsumer(String group) {
    Map<String, Object> props = new HashMap<>();
    props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, embeddedKafka.getBrokersAsString());
    props.put(ConsumerConfig.GROUP_ID_CONFIG, group);
    props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    return new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer());
  }

  private static List<String> poll(KafkaConsumer<String, String> consumer, int count) {
    List<String> values = new ArrayList<>();
    long deadline = System.nanoTime() + SECONDS.toNanos(30);
    while (values.size() < count && System.nanoTime() < deadline) {
      for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(100))) {
        values.add(record.value());
      }
    }
    return values;
  }

  private static final class NoopSink implements Sink {
    @Override
    public void accept(int messageCount, ByteBuffer buffer) {}

    @Override
    public void register(EventListener listener) {}
  }

  private static final class TransactionHeaderExtractor implements DataStreamsTransactionExtractor {
    @Override
    public String getName() {
      return TRANSACTION_CHECKPOINT;
    }

    @Override
    public Type getType() {
      return Type.KAFKA_CONSUME_HEADERS;
    }

    @Override
    public String getValue() {
      return TRANSACTION_HEADER;
    }
  }

  private static final class DataStreamsTraceConfig implements TraceConfig, Supplier<TraceConfig> {
    @Override
    public TraceConfig get() {
      return this;
    }

    @Override
    public boolean isTraceEnabled() {
      return true;
    }

    @Override
    public boolean isRuntimeMetricsEnabled() {
      return true;
    }

    @Override
    public boolean isLogsInjectionEnabled() {
      return true;
    }

    @Override
    public boolean isDataStreamsEnabled() {
      return true;
    }

    @Override
    public Map<String, String> getServiceMapping() {
      return null;
    }

    @Override
    public Map<String, String> getRequestHeaderTags() {
      return null;
    }

    @Override
    public Map<String, String> getResponseHeaderTags() {
      return null;
    }

    @Override
    public Map<String, String> getBaggageMapping() {
      return null;
    }

    @Override
    public Double getTraceSampleRate() {
      return null;
    }

    @Override
    public Map<String, String> getTracingTags() {
      return null;
    }

    @Override
    public Pair<String, CharSequence> getPreferredServiceNameAndSource() {
      return null;
    }

    @Override
    public List<? extends SpanSamplingRule> getSpanSamplingRules() {
      return null;
    }

    @Override
    public List<? extends TraceSamplingRule> getTraceSamplingRules() {
      return null;
    }

    @Override
    public List<DataStreamsTransactionExtractor> getDataStreamsTransactionExtractors() {
      return Collections.singletonList(new TransactionHeaderExtractor());
    }
  }
}
