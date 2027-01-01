package datadog.trace.instrumentation.kafka_connect;

import static java.util.Collections.singleton;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.metrics.api.Histograms;
import datadog.metrics.impl.DDSketchHistograms;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.core.datastreams.StatsGroup;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.io.File;
import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.utils.Time;
import org.apache.kafka.connect.connector.policy.AllConnectorClientConfigOverridePolicy;
import org.apache.kafka.connect.connector.policy.ConnectorClientConfigOverridePolicy;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.runtime.Herder;
import org.apache.kafka.connect.runtime.Worker;
import org.apache.kafka.connect.runtime.WorkerConfig;
import org.apache.kafka.connect.runtime.isolation.Plugins;
import org.apache.kafka.connect.runtime.rest.entities.ConnectorInfo;
import org.apache.kafka.connect.runtime.standalone.StandaloneConfig;
import org.apache.kafka.connect.runtime.standalone.StandaloneHerder;
import org.apache.kafka.connect.storage.FileOffsetBackingStore;
import org.apache.kafka.connect.storage.MemoryConfigBackingStore;
import org.apache.kafka.connect.storage.StatusBackingStore;
import org.apache.kafka.connect.storage.StringConverter;
import org.apache.kafka.connect.util.FutureCallback;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.test.EmbeddedKafkaBroker;

@WithConfig(key = GeneralConfig.DATA_STREAMS_ENABLED, value = "true")
class DebeziumSourceCheckpointForkedTest extends AbstractInstrumentationTest {
  private static final String PROPAGATION_HEADER = "dd-pathway-ctx-base64";
  private static final String ORDERS_TOPIC = "dbserver1.public.orders";
  private static final String PLAIN_TOPIC = "cdc-plain-topic";
  private static final String CUSTOMERS_TOPIC = "dbserver2.public.customers";
  private static final String STATUS_TOPIC = "cdc-connect-status";
  private static final double COMMIT_LAG_SECONDS =
      DebeziumEnvelopeSourceTask.COMMIT_LAG_MILLIS / 1000.0;

  private static EmbeddedKafkaBroker broker;
  private static File offsetFile;
  private static Worker worker;
  private static Herder herder;
  private static TopicStatusRelayStore statusStore;

  @BeforeAll
  static void startConnect() throws Exception {
    Histograms.register(DDSketchHistograms.FACTORY);
    broker =
        new EmbeddedKafkaBroker(
            1, false, 1, ORDERS_TOPIC, PLAIN_TOPIC, CUSTOMERS_TOPIC, STATUS_TOPIC);
    broker.afterPropertiesSet();
    String bootstrapServers = broker.getBrokersAsString();

    Properties adminProps = new Properties();
    adminProps.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    String clusterId;
    try (AdminClient admin = AdminClient.create(adminProps)) {
      clusterId = admin.describeCluster().clusterId().get(30, SECONDS);
    }

    offsetFile = File.createTempFile("cdc-connect-offsets", ".dat");
    Map<String, String> workerProps = new HashMap<>();
    workerProps.put(WorkerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    workerProps.put(WorkerConfig.KEY_CONVERTER_CLASS_CONFIG, StringConverter.class.getName());
    workerProps.put(WorkerConfig.VALUE_CONVERTER_CLASS_CONFIG, StringConverter.class.getName());
    workerProps.put(
        StandaloneConfig.OFFSET_STORAGE_FILE_FILENAME_CONFIG, offsetFile.getAbsolutePath());
    workerProps.put(WorkerConfig.PLUGIN_PATH_CONFIG, "");

    Plugins plugins = new Plugins(workerProps);
    plugins.compareAndSwapWithDelegatingLoader();
    StandaloneConfig workerConfig = new StandaloneConfig(workerProps);
    FileOffsetBackingStore offsetStore = new FileOffsetBackingStore();
    offsetStore.configure(workerConfig);
    ConnectorClientConfigOverridePolicy policy = new AllConnectorClientConfigOverridePolicy();
    worker = new Worker("cdc-worker", Time.SYSTEM, plugins, workerConfig, offsetStore, policy);
    statusStore = new TopicStatusRelayStore(bootstrapServers, STATUS_TOPIC);
    Constructor<StandaloneHerder> herderConstructor =
        StandaloneHerder.class.getDeclaredConstructor(
            Worker.class,
            String.class,
            String.class,
            StatusBackingStore.class,
            MemoryConfigBackingStore.class,
            ConnectorClientConfigOverridePolicy.class);
    herderConstructor.setAccessible(true);
    herder =
        herderConstructor.newInstance(
            worker,
            worker.workerId(),
            clusterId,
            statusStore,
            new MemoryConfigBackingStore(worker.configTransformer()),
            policy);
    worker.start();
    herder.start();
  }

  @AfterAll
  static void stopConnect() {
    if (herder != null) {
      herder.stop();
    }
    if (worker != null) {
      worker.stop();
    }
    if (statusStore != null) {
      statusStore.close();
    }
    if (broker != null) {
      broker.destroy();
    }
    if (offsetFile != null) {
      offsetFile.delete();
    }
  }

  @Test
  void changeEventsStartPathwayAtSourceTable() throws Exception {
    Map<String, String> connector = connectorConfig("cdc-orders-connector", "dbserver1", "orders");
    connector.put("plain.topic", PLAIN_TOPIC);
    connector.put("script", "c,plain,d,tombstone,plain-null");
    addConnector(connector);

    for (ConsumerRecord<String, String> record :
        consume("cdc-orders-group", 5, ORDERS_TOPIC, PLAIN_TOPIC)) {
      assertEquals(1, headerCount(record), () -> "pathway headers on " + record);
    }

    List<StatsGroup> table = waitForGroups("in", "postgresql", "inventory.public.orders", 3);
    List<StatsGroup> produced = waitForGroups("out", "kafka", ORDERS_TOPIC, 3);
    List<StatsGroup> consumed = waitForGroups("in", "kafka", ORDERS_TOPIC, 3);
    List<StatsGroup> plain = waitForGroups("out", "kafka", PLAIN_TOPIC, 2);

    assertEquals(singleton(0L), parentHashes(table));
    assertEquals(1, hashes(table).size());
    assertEquals(hashes(table), parentHashes(produced));
    assertEquals(hashes(produced), parentHashes(consumed));
    assertEquals(singleton(0L), parentHashes(plain));
    assertEquals(3.0, pointCount(table));
    assertTopicStatusWritesAreRoots("cdc-orders-connector", ORDERS_TOPIC);

    assertTrue(minEdgeLatency(table) >= COMMIT_LAG_SECONDS * 0.9, () -> "edge " + table);
    assertTrue(maxEdgeLatency(table) < COMMIT_LAG_SECONDS * 4, () -> "edge " + table);
    assertTrue(maxEdgeLatency(produced) < COMMIT_LAG_SECONDS * 0.9, () -> "edge " + produced);
    assertTrue(minPathwayLatency(produced) >= COMMIT_LAG_SECONDS * 0.9, () -> "path " + produced);
    assertTrue(minPathwayLatency(consumed) >= COMMIT_LAG_SECONDS * 0.9, () -> "path " + consumed);
  }

  @Test
  void transformedChangeEventsStartPathwayAtSourceTable() throws Exception {
    Map<String, String> connector =
        connectorConfig("cdc-customers-connector", "dbserver2", "customers");
    connector.put("script", "c,u");
    connector.put("transforms", "after");
    connector.put(
        "transforms.after.type", "org.apache.kafka.connect.transforms.ExtractField$Value");
    connector.put("transforms.after.field", "after");
    addConnector(connector);

    for (ConsumerRecord<String, String> record :
        consume("cdc-customers-group", 2, CUSTOMERS_TOPIC)) {
      assertEquals(1, headerCount(record), () -> "pathway headers on " + record);
      assertFalse(record.value().contains("source"), () -> "not transformed: " + record);
    }

    List<StatsGroup> table = waitForGroups("in", "postgresql", "inventory.public.customers", 2);
    List<StatsGroup> produced = waitForGroups("out", "kafka", CUSTOMERS_TOPIC, 2);
    List<StatsGroup> consumed = waitForGroups("in", "kafka", CUSTOMERS_TOPIC, 2);

    assertEquals(singleton(0L), parentHashes(table));
    assertEquals(hashes(table), parentHashes(produced));
    assertEquals(hashes(produced), parentHashes(consumed));
    assertTrue(minPathwayLatency(consumed) >= COMMIT_LAG_SECONDS * 0.9, () -> "path " + consumed);
    assertTopicStatusWritesAreRoots("cdc-customers-connector", CUSTOMERS_TOPIC);
  }

  @Test
  void namesTableFromSourceBlock() {
    Schema mysqlSchema =
        SchemaBuilder.struct()
            .field("connector", Schema.STRING_SCHEMA)
            .field("ts_ms", Schema.INT64_SCHEMA)
            .field("db", Schema.STRING_SCHEMA)
            .field("table", Schema.OPTIONAL_STRING_SCHEMA)
            .build();
    DebeziumSourceCheckpoint mysql =
        DebeziumSourceCheckpoint.fromSource(
            new Struct(mysqlSchema)
                .put("connector", "mysql")
                .put("ts_ms", 1700000000000L)
                .put("db", "inventory")
                .put("table", "orders"));
    assertNotNull(mysql);
    assertEquals("mysql", mysql.type());
    assertEquals("inventory.orders", mysql.table());
    assertEquals(1700000000000L, mysql.commitMillis());

    Schema mongoSchema =
        SchemaBuilder.struct()
            .field("connector", Schema.STRING_SCHEMA)
            .field("ts_ms", Schema.INT64_SCHEMA)
            .field("db", Schema.STRING_SCHEMA)
            .field("rs", Schema.STRING_SCHEMA)
            .field("collection", Schema.STRING_SCHEMA)
            .build();
    DebeziumSourceCheckpoint mongo =
        DebeziumSourceCheckpoint.fromSource(
            new Struct(mongoSchema)
                .put("connector", "mongodb")
                .put("ts_ms", 1700000000000L)
                .put("db", "inventory")
                .put("rs", "rs0")
                .put("collection", "customers"));
    assertNotNull(mongo);
    assertEquals("mongodb", mongo.type());
    assertEquals("inventory.customers", mongo.table());

    assertNull(
        DebeziumSourceCheckpoint.fromSource(
            new Struct(mysqlSchema)
                .put("connector", "mysql")
                .put("ts_ms", 1700000000000L)
                .put("db", "inventory")));
  }

  private static Map<String, String> connectorConfig(String name, String server, String table) {
    Map<String, String> config = new HashMap<>();
    config.put("name", name);
    config.put("connector.class", DebeziumEnvelopeSourceConnector.class.getName());
    config.put("tasks.max", "1");
    config.put("server.name", server);
    config.put("table.name", table);
    return config;
  }

  private static void addConnector(Map<String, String> config) throws Exception {
    FutureCallback<Herder.Created<ConnectorInfo>> callback = new FutureCallback<>();
    herder.putConnectorConfig(config.get("name"), config, false, callback);
    callback.get(30, SECONDS);
  }

  private static List<ConsumerRecord<String, String>> consume(
      String group, int count, String... topics) {
    Properties props = new Properties();
    props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString());
    props.put(ConsumerConfig.GROUP_ID_CONFIG, group);
    props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    List<ConsumerRecord<String, String>> received = new ArrayList<>();
    try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
      consumer.subscribe(Arrays.asList(topics));
      long deadline = System.nanoTime() + SECONDS.toNanos(30);
      while (received.size() < count && System.nanoTime() < deadline) {
        for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
          received.add(record);
        }
      }
    }
    assertEquals(count, received.size(), () -> "records on " + Arrays.toString(topics));
    return received;
  }

  private static void assertTopicStatusWritesAreRoots(String connector, String topic) {
    new PollingConditions(15)
        .eventually(() -> assertNotNull(statusStore.getTopic(connector, topic)));
    List<StatsGroup> status = waitForGroups("out", "kafka", STATUS_TOPIC, statusStore.sent());
    assertEquals(singleton(0L), parentHashes(status), () -> "topic status writes " + status);
  }

  private static int headerCount(ConsumerRecord<String, String> record) {
    int count = 0;
    for (Header ignored : record.headers().headers(PROPAGATION_HEADER)) {
      count++;
    }
    return count;
  }

  private static List<StatsGroup> waitForGroups(
      String direction, String type, String topic, int points) {
    new PollingConditions(15)
        .eventually(() -> {
          double recorded = pointCount(groups(direction, type, topic));
          assertTrue(
              recorded >= points,
              () -> recorded + " points on " + direction + " " + type + " " + topic);
        });
    return groups(direction, type, topic);
  }

  private static List<StatsGroup> groups(String direction, String type, String topic) {
    return dsmWriter.getGroups().stream()
        .filter(group -> ("direction:" + direction).equals(group.getTags().getDirection()))
        .filter(group -> ("type:" + type).equals(group.getTags().getType()))
        .filter(group -> ("topic:" + topic).equals(group.getTags().getTopic()))
        .collect(toList());
  }

  private static double pointCount(List<StatsGroup> groups) {
    return groups.stream().mapToDouble(group -> group.getEdgeLatency().getCount()).sum();
  }

  private static Set<Long> hashes(List<StatsGroup> groups) {
    return groups.stream().map(StatsGroup::getHash).collect(toSet());
  }

  private static Set<Long> parentHashes(List<StatsGroup> groups) {
    return groups.stream().map(StatsGroup::getParentHash).collect(toSet());
  }

  private static double minEdgeLatency(List<StatsGroup> groups) {
    return groups.stream()
        .mapToDouble(group -> group.getEdgeLatency().getMinValue())
        .min()
        .orElse(-1);
  }

  private static double maxEdgeLatency(List<StatsGroup> groups) {
    return groups.stream()
        .mapToDouble(group -> group.getEdgeLatency().getMaxValue())
        .max()
        .orElse(-1);
  }

  private static double minPathwayLatency(List<StatsGroup> groups) {
    return groups.stream()
        .mapToDouble(group -> group.getPathwayLatency().getMinValue())
        .min()
        .orElse(-1);
  }
}
