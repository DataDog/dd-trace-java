import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.instrumentation.kafka_common.ConnectInternalTopics
import datadog.trace.instrumentation.kafka_connect.SpawningSourceConnector
import datadog.trace.instrumentation.kafka_connect.SpawningSourceTask
import datadog.trace.core.datastreams.StatsGroup
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.utils.Time
import org.apache.kafka.connect.connector.policy.AllConnectorClientConfigOverridePolicy
import org.apache.kafka.connect.connector.policy.ConnectorClientConfigOverridePolicy
import org.apache.kafka.connect.runtime.Herder
import org.apache.kafka.connect.runtime.Worker
import org.apache.kafka.connect.runtime.TaskStatus
import org.apache.kafka.connect.runtime.WorkerConfig
import org.apache.kafka.connect.runtime.distributed.DistributedConfig
import org.apache.kafka.connect.runtime.isolation.Plugins
import org.apache.kafka.connect.runtime.rest.entities.ConnectorInfo
import org.apache.kafka.connect.runtime.standalone.StandaloneConfig
import org.apache.kafka.connect.runtime.standalone.StandaloneHerder
import org.apache.kafka.connect.json.JsonConverter
import org.apache.kafka.connect.storage.FileOffsetBackingStore
import org.apache.kafka.connect.storage.KafkaStatusBackingStore
import org.apache.kafka.connect.util.Callback
import org.apache.kafka.connect.util.ConnectorTaskId
import org.apache.kafka.connect.util.KafkaBasedLog
import org.springframework.kafka.test.EmbeddedKafkaBroker
import spock.lang.Shared
import spock.util.concurrent.PollingConditions

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ConnectWorkerInstrumentationTest extends InstrumentationSpecification {
  private static final String SOURCE_TOPIC = 'source-test-topic'
  private static final String SINK_TOPIC = 'sink-test-topic'
  private static final String NORMAL_TOPIC = 'normal-test-topic'
  private static final String STATUS_TOPIC = 'test-cluster-status'
  private static final String LOG_TOPIC = 'orders-connector-offsets'
  private static final String CALLBACK_INTERNAL_TOPIC = 'mm2-offset-syncs.callback.internal'
  private static final String MARKER_TOPIC = 'marker-test-topic'
  private static final String CALLBACK_INPUT_TOPIC = 'callback-input-topic'
  // Topics a connector's task produces to from other threads, by SpawningSourceTask mode
  private static final Map<String, String> HANDOFF_TOPICS = [
    thread    : 'handoff-thread-topic',
    pool      : 'handoff-pool-a-topic',
    poolB     : 'handoff-pool-b-topic',
    prestarted: 'handoff-prestarted-topic',
    callback  : 'handoff-callback-topic',
    trigger   : 'handoff-trigger-topic'
  ]
  // MirrorMaker 2 topics written by task producers, matched by name
  private static final List<String> NAMED_INTERNAL_TOPICS = ['mm2-offset-syncs.source.internal', 'source.checkpoints.internal']
  // Topics that only look internal, so they keep their checkpoints
  private static final List<String> KEPT_TOPICS = [NORMAL_TOPIC, 'heartbeats', 'source.heartbeats', '_connect-offsets']

  @Shared
  EmbeddedKafkaBroker embeddedKafka = new EmbeddedKafkaBroker(1, false, 1, [
    SOURCE_TOPIC,
    SINK_TOPIC,
    LOG_TOPIC,
    CALLBACK_INTERNAL_TOPIC,
    MARKER_TOPIC,
    CALLBACK_INPUT_TOPIC
  ] + HANDOFF_TOPICS.values() + NAMED_INTERNAL_TOPICS + KEPT_TOPICS as String[])

  def setupSpec() {
    embeddedKafka.afterPropertiesSet() // Initializes the broker
  }

  def cleanupSpec() {
    embeddedKafka.destroy()
  }

  def "test kafka-connect instrumentation"() {
    // Kafka bootstrap servers from the embedded broker
    String bootstrapServers = embeddedKafka.getBrokersAsString()

    // Retrieve Kafka cluster ID
    String clusterId = getClusterId(bootstrapServers)

    // Create a temporary file with a test message
    File tempFile = File.createTempFile("test-message", ".txt")
    File offsetFile = new File(tempFile.parentFile, "connect-source-offsets-${UUID.randomUUID()}")
    offsetFile.deleteOnExit()

    def (Worker worker, Herder herder) = startStandaloneWorker(standaloneWorkerProps(bootstrapServers, offsetFile), clusterId)

    // Connector configuration
    Map<String, String> connectorProps = [
      'name'          : 'file-source-connector',
      'connector.class': 'org.apache.kafka.connect.file.FileStreamSourceConnector',
      'tasks.max'     : '1',
      'file'          : tempFile.getAbsolutePath(),
      'topic'         : SOURCE_TOPIC
    ]

    when:
    addConnector(herder, connectorProps)

    tempFile.write("Hello Kafka\n")

    // Consume the message from Kafka
    Properties consumerProps = new Properties()
    consumerProps.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    consumerProps.put(ConsumerConfig.GROUP_ID_CONFIG, "test-consumer-group")
    consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
    consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringDeserializer")
    consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringDeserializer")

    KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProps)
    consumer.subscribe([SOURCE_TOPIC])

    String receivedMessage = null
    for (int i = 0; i < 10; i++) {
      // Try for up to 10 seconds
      ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(1))
      if (!records.isEmpty()) {
        receivedMessage = records.iterator().next().value()
        break
      }
    }
    then:
    receivedMessage == "Hello Kafka"

    List<StatsGroup> pathway = waitForPathway(SOURCE_TOPIC, "test-consumer-group")
    StatsGroup first = pathway[0]
    verifyAll(first) {
      tags.hasAllTags(
        "direction:out",
        "topic:" + SOURCE_TOPIC,
        "type:kafka"
        )
    }

    StatsGroup second = pathway[1]
    verifyAll(second) {
      tags.hasAllTags("direction:in", "group:test-consumer-group", "topic:" + SOURCE_TOPIC, "type:kafka")
    }
    TEST_DATA_STREAMS_WRITER.getServices().contains('file-source-connector')


    cleanup:
    consumer?.close()
    herder?.stop()
    worker?.stop()
    tempFile?.delete()
    offsetFile?.delete()
  }

  def "test kafka-connect sink instrumentation"() {
    String bootstrapServers = embeddedKafka.getBrokersAsString()

    String clusterId = getClusterId(bootstrapServers)

    // Create a temporary file where the sink connector should write
    File sinkFile = File.createTempFile("sink-messages", ".txt")
    if (sinkFile.exists()) {
      sinkFile.delete()
    }
    sinkFile.deleteOnExit()
    File offsetFile = new File(sinkFile.parentFile, "connect-sink-offsets-${UUID.randomUUID()}")
    offsetFile.deleteOnExit()

    def (Worker worker, Herder herder) = startStandaloneWorker(standaloneWorkerProps(bootstrapServers, offsetFile), clusterId)

    // Create the sink connector configuration
    Map<String, String> connectorProps = [
      'name'           : 'file-sink-connector',
      'connector.class': 'org.apache.kafka.connect.file.FileStreamSinkConnector',
      'tasks.max'      : '1',
      'file'           : sinkFile.getAbsolutePath(),
      'topics'         : SINK_TOPIC
    ]

    when:
    addConnector(herder, connectorProps)

    // Produce a message to the topic that we expect to be written to the file
    Properties producerProps = new Properties()
    producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")

    KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps)
    producer.send(new ProducerRecord<>(SINK_TOPIC, "key1", "Hello Kafka Sink"))
    producer.flush()
    producer.close()

    for (int i = 0; i < 100; i++) {
      // Try for up to 10 seconds
      Thread.sleep(100)
      if (sinkFile.text.contains("Hello Kafka Sink")) {
        break
      }
    }

    String fileContents = sinkFile.text
    then:
    fileContents.contains("Hello Kafka Sink")

    List<StatsGroup> pathway = waitForPathway(SINK_TOPIC, "connect-file-sink-connector")
    StatsGroup first = pathway[0]
    verifyAll(first) {
      tags.hasAllTags("direction:out", "topic:" + SINK_TOPIC, "type:kafka")
    }

    StatsGroup second = pathway[1]
    verifyAll(second) {
      tags.hasAllTags("direction:in", "group:connect-file-sink-connector", "topic:" + SINK_TOPIC, "type:kafka")
    }
    TEST_DATA_STREAMS_WRITER.getServices().contains('file-sink-connector')


    cleanup:
    herder?.stop()
    worker?.stop()
    sinkFile?.delete()
    offsetFile?.delete()
  }

  def "test work a task hands to other threads reports the connector service name"() {
    String bootstrapServers = embeddedKafka.getBrokersAsString()
    String clusterId = getClusterId(bootstrapServers)
    File offsetFile = File.createTempFile("connect-handoff-offsets", ".txt")
    offsetFile.deleteOnExit()
    Properties producerProps = new Properties()
    producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    // Created outside any task, so their network threads and the prestarted pool have no name
    SpawningSourceTask.sharedProducer = new KafkaProducer<>(producerProps)
    SpawningSourceTask.callbackProducer = new KafkaProducer<>(producerProps)
    ThreadPoolExecutor prestarted = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>())
    prestarted.prestartAllCoreThreads()
    SpawningSourceTask.prestartedPool = prestarted
    // The callback mode sends from a network thread, which must not wait for metadata
    SpawningSourceTask.callbackProducer.partitionsFor(HANDOFF_TOPICS.callback)
    def (Worker worker, Herder herder) = startStandaloneWorker(standaloneWorkerProps(bootstrapServers, offsetFile), clusterId)

    when:
    addConnector(herder, handoffConnector('thread-connector', 'thread', HANDOFF_TOPICS.thread, bootstrapServers))
    // The first pool task creates the shared pool's thread, from its connector's task thread
    addConnector(herder, handoffConnector('pool-a-connector', 'pool', HANDOFF_TOPICS.pool, bootstrapServers))
    waitForGroup('pool-a-connector', "direction:out", "topic:" + HANDOFF_TOPICS.pool, "type:kafka")
    addConnector(herder, handoffConnector('pool-b-connector', 'pool', HANDOFF_TOPICS.poolB, bootstrapServers))
    addConnector(herder, handoffConnector('prestarted-connector', 'prestarted', HANDOFF_TOPICS.prestarted, bootstrapServers))
    addConnector(herder, handoffConnector('callback-connector', 'callback', HANDOFF_TOPICS.callback, bootstrapServers))

    then:
    waitForGroup('thread-connector', "direction:out", "topic:" + HANDOFF_TOPICS.thread, "type:kafka")
    waitForGroup('pool-b-connector', "direction:out", "topic:" + HANDOFF_TOPICS.poolB, "type:kafka")
    waitForGroup('prestarted-connector', "direction:out", "topic:" + HANDOFF_TOPICS.prestarted, "type:kafka")
    waitForGroup('callback-connector', "direction:out", "topic:" + HANDOFF_TOPICS.callback, "type:kafka")
    // and under no other service: not another connector, not the default
    [
      thread    : 'thread-connector',
      pool      : 'pool-a-connector',
      poolB     : 'pool-b-connector',
      prestarted: 'prestarted-connector',
      callback  : 'callback-connector'
    ].every { mode, connector ->
      TEST_DATA_STREAMS_WRITER.services.findAll { it != connector }.every { service ->
        TEST_DATA_STREAMS_WRITER.getGroupsForService(service).every {
          !it.tags.hasAllTags("direction:out", "topic:" + HANDOFF_TOPICS[mode])
        }
      }
    }

    cleanup:
    herder?.stop()
    worker?.stop()
    SpawningSourceTask.shutdownSharedPool()
    prestarted?.shutdownNow()
    SpawningSourceTask.sharedProducer?.close()
    SpawningSourceTask.callbackProducer?.close()
    SpawningSourceTask.prestartedPool = null
    SpawningSourceTask.sharedProducer = null
    SpawningSourceTask.callbackProducer = null
    offsetFile?.delete()
  }

  def "test kafka-connect internal topics get no checkpoints"() {
    String bootstrapServers = embeddedKafka.getBrokersAsString()
    Map<String, String> distributedProps = [
      (WorkerConfig.BOOTSTRAP_SERVERS_CONFIG)                    : bootstrapServers,
      (WorkerConfig.KEY_CONVERTER_CLASS_CONFIG)                  : 'org.apache.kafka.connect.storage.StringConverter',
      (WorkerConfig.VALUE_CONVERTER_CLASS_CONFIG)                : 'org.apache.kafka.connect.storage.StringConverter',
      (DistributedConfig.GROUP_ID_CONFIG)                        : 'internal-topics-test',
      (DistributedConfig.OFFSET_STORAGE_TOPIC_CONFIG)            : 'test-cluster-offsets',
      (DistributedConfig.CONFIG_TOPIC_CONFIG)                    : 'test-cluster-configs',
      (DistributedConfig.STATUS_STORAGE_TOPIC_CONFIG)            : STATUS_TOPIC,
      (DistributedConfig.STATUS_STORAGE_REPLICATION_FACTOR_CONFIG): '1',
      (DistributedConfig.STATUS_STORAGE_PARTITIONS_CONFIG)       : '1'
    ]
    // The status store's KafkaBasedLog registers its topic
    DistributedConfig distributedConfig = new DistributedConfig(distributedProps)
    JsonConverter internalConverter = new JsonConverter()
    internalConverter.configure(['schemas.enable': 'false'], false)
    KafkaStatusBackingStore statusStore = new KafkaStatusBackingStore(Time.SYSTEM, internalConverter)
    statusStore.configure(distributedConfig)
    statusStore.start()
    ConnectorTaskId taskId = new ConnectorTaskId('status-connector', 0)

    Properties producerProps = new Properties()
    producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    Properties consumerProps = new Properties()
    consumerProps.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    consumerProps.put(ConsumerConfig.GROUP_ID_CONFIG, "internal-topics-consumer")
    consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
    consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringDeserializer")
    consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringDeserializer")
    KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps)
    KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProps)

    when:
    // Connect writes the status topic and reads it back with its own consumer
    statusStore.put(new TaskStatus(taskId, TaskStatus.State.RUNNING, 'worker-1', 0))
    new PollingConditions(timeout: 10).eventually {
      assert statusStore.get(taskId) != null
    }
    List<String> allTopics = NAMED_INTERNAL_TOPICS + KEPT_TOPICS
    for (String topic : allTopics) {
      producer.send(new ProducerRecord<>(topic, "key", "value"))
    }
    producer.flush()

    consumer.subscribe(allTopics)
    Set<String> consumedTopics = []
    for (int i = 0; i < 20 && consumedTopics.size() < allTopics.size(); i++) {
      consumer.poll(Duration.ofSeconds(1)).each { consumedTopics.add(it.topic()) }
    }
    consumer.commitSync()

    then:
    statusStore.get(taskId) != null
    consumedTopics == allTopics as Set
    // The kept topics still get full pathways, which also means the earlier points were flushed
    KEPT_TOPICS.every { waitForPathway(it, "internal-topics-consumer").size() == 2 }
    List<String> internalTopics = NAMED_INTERNAL_TOPICS + [STATUS_TOPIC]
    TEST_DATA_STREAMS_WRITER.groups.findAll { group ->
      internalTopics.any { group.tags.hasAllTags("topic:" + it) }
    }.isEmpty()
    TEST_DATA_STREAMS_WRITER.backlogs.findAll { tags ->
      internalTopics.any { tags.hasAllTags("topic:" + it) }
    }.isEmpty()

    cleanup:
    consumer?.close()
    producer?.close()
    statusStore?.stop()
  }

  def "test any KafkaBasedLog topic gets no checkpoints"() {
    // Connect builds a KafkaBasedLog for a connector's own offsets.storage.topic too, whose
    // name is in no worker config
    String bootstrapServers = embeddedKafka.getBrokersAsString()
    Map<String, Object> producerProps = [
      (ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)     : bootstrapServers,
      (ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG)  : 'org.apache.kafka.common.serialization.StringSerializer',
      (ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG): 'org.apache.kafka.common.serialization.StringSerializer'
    ]
    Map<String, Object> consumerProps = [
      (ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG)       : bootstrapServers,
      (ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG)  : 'org.apache.kafka.common.serialization.StringDeserializer',
      (ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG): 'org.apache.kafka.common.serialization.StringDeserializer'
    ]
    List<String> readValues = [].asSynchronized()
    Callback<ConsumerRecord<String, String>> consumed = new Callback<ConsumerRecord<String, String>>() {
        @Override
        void onCompletion(Throwable error, ConsumerRecord<String, String> record) {
          readValues.add(record.value())
        }
      }
    KafkaBasedLog<String, String> log =
      new KafkaBasedLog<>(LOG_TOPIC, producerProps, consumerProps, consumed, Time.SYSTEM, {} as Runnable)
    log.start()

    when:
    log.send("key", "offset")
    log.readToEnd().get(10, TimeUnit.SECONDS)
    // A normal topic flushes the points recorded so far
    KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps)
    producer.send(new ProducerRecord<>(NORMAL_TOPIC, "key", "normal")).get(10, TimeUnit.SECONDS)
    producer.close()

    then:
    readValues == ["offset"]
    waitForGroup(null, "direction:out", "topic:" + NORMAL_TOPIC, "type:kafka")
    TEST_DATA_STREAMS_WRITER.groups.findAll { it.tags.hasAllTags("topic:" + LOG_TOPIC) }.isEmpty()
    TEST_DATA_STREAMS_WRITER.backlogs.findAll { it.hasAllTags("topic:" + LOG_TOPIC) }.isEmpty()

    cleanup:
    log?.stop()
  }

  def "test a send to an internal topic from a callback does not repeat the earlier point"() {
    // MirrorMaker 2 replicates a consumed record, then sends an offset sync with a second producer
    // from that send's callback. Both sends share the consumed record's pathway.
    String bootstrapServers = embeddedKafka.getBrokersAsString()
    ConnectInternalTopics.register(CALLBACK_INTERNAL_TOPIC)
    Properties producerProps = new Properties()
    producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringSerializer")
    Properties consumerProps = new Properties()
    consumerProps.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    consumerProps.put(ConsumerConfig.GROUP_ID_CONFIG, "callback-consumer")
    consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
    consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringDeserializer")
    consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, "org.apache.kafka.common.serialization.StringDeserializer")
    KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps)
    KafkaProducer<String, String> syncProducer = new KafkaProducer<>(producerProps)
    KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProps)
    producer.send(new ProducerRecord<>(CALLBACK_INPUT_TOPIC, "key", "seed")).get(10, TimeUnit.SECONDS)
    consumer.subscribe([CALLBACK_INPUT_TOPIC])
    CountDownLatch internalSent = new CountDownLatch(1)

    when:
    boolean replicated = false
    for (int i = 0; i < 20 && !replicated; i++) {
      // The consume span is active while the loop body runs
      for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofSeconds(1))) {
        producer.send(new ProducerRecord<>(NORMAL_TOPIC, "key", record.value()), { metadata, error ->
          syncProducer.send(new ProducerRecord<>(CALLBACK_INTERNAL_TOPIC, "key", "sync"), { m, e ->
            internalSent.countDown()
          } as org.apache.kafka.clients.producer.Callback)
        } as org.apache.kafka.clients.producer.Callback)
        replicated = true
      }
    }
    assert replicated
    assert internalSent.await(10, TimeUnit.SECONDS)
    // A later point flushes the points recorded so far
    producer.send(new ProducerRecord<>(MARKER_TOPIC, "key", "marker")).get(10, TimeUnit.SECONDS)

    then:
    waitForGroup(null, "direction:out", "topic:" + MARKER_TOPIC, "type:kafka")
    TEST_DATA_STREAMS_WRITER.groups.findAll {
      it.tags.hasAllTags("direction:out", "topic:" + NORMAL_TOPIC)
    }.sum { it.pathwayLatency.count } == 1
    TEST_DATA_STREAMS_WRITER.groups.findAll { it.tags.hasAllTags("topic:" + CALLBACK_INTERNAL_TOPIC) }.isEmpty()

    cleanup:
    consumer?.close()
    syncProducer?.close()
    producer?.close()
  }

  private static String getClusterId(String bootstrapServers) {
    Properties adminProps = new Properties()
    adminProps.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
    try (AdminClient adminClient = AdminClient.create(adminProps)) {
      String clusterId = adminClient.describeCluster().clusterId().get()
      assert clusterId != null : "Cluster ID is null"
      return clusterId
    }
  }

  private static Map<String, String> handoffConnector(String name, String mode, String topic, String bootstrapServers) {
    return [
      'name'                                 : name,
      'connector.class'                      : SpawningSourceConnector.name,
      'tasks.max'                            : '1',
      (SpawningSourceTask.MODE)              : mode,
      (SpawningSourceTask.TOPIC)             : topic,
      (SpawningSourceTask.TRIGGER_TOPIC)     : HANDOFF_TOPICS.trigger,
      (SpawningSourceTask.BOOTSTRAP_SERVERS) : bootstrapServers
    ]
  }

  /** Starts a standalone worker and herder; returns them as [worker, herder]. */
  private static List startStandaloneWorker(Map<String, String> workerProps, String clusterId) {
    Plugins plugins = new Plugins(workerProps)
    plugins.compareAndSwapWithDelegatingLoader()
    FileOffsetBackingStore offsetBackingStore = new FileOffsetBackingStore()
    WorkerConfig workerConfig = new StandaloneConfig(workerProps)
    offsetBackingStore.configure(workerConfig)
    ConnectorClientConfigOverridePolicy policy = new AllConnectorClientConfigOverridePolicy()
    Worker worker = new Worker("worker-1", Time.SYSTEM, plugins, workerConfig, offsetBackingStore, policy)
    Herder herder = new StandaloneHerder(worker, clusterId, policy)
    worker.start()
    herder.start()
    return [worker, herder]
  }

  private static void addConnector(Herder herder, Map<String, String> connectorProps) {
    String name = connectorProps['name']
    CountDownLatch added = new CountDownLatch(1)
    AtomicReference<Throwable> failure = new AtomicReference<>()
    herder.putConnectorConfig(name, connectorProps, false, new Callback<Herder.Created<ConnectorInfo>>() {
      @Override
      void onCompletion(Throwable error, Herder.Created<ConnectorInfo> result) {
        failure.set(error)
        added.countDown()
      }
    })
    assert added.await(10, TimeUnit.SECONDS) : "Connector " + name + " was not added in time"
    assert failure.get() == null : "Connector " + name + " failed: " + failure.get()
  }

  private static Map<String, String> standaloneWorkerProps(String bootstrapServers, File offsetFile) {
    return [
      (WorkerConfig.BOOTSTRAP_SERVERS_CONFIG)                : bootstrapServers,
      (WorkerConfig.KEY_CONVERTER_CLASS_CONFIG)              : "org.apache.kafka.connect.storage.StringConverter",
      (WorkerConfig.VALUE_CONVERTER_CLASS_CONFIG)            : "org.apache.kafka.connect.storage.StringConverter",
      (StandaloneConfig.OFFSET_STORAGE_FILE_FILENAME_CONFIG) : offsetFile.absolutePath,
      (WorkerConfig.INTERNAL_KEY_CONVERTER_CLASS_CONFIG)     : "org.apache.kafka.connect.json.JsonConverter",
      (WorkerConfig.INTERNAL_VALUE_CONVERTER_CLASS_CONFIG)   : "org.apache.kafka.connect.json.JsonConverter",
      (WorkerConfig.PLUGIN_PATH_CONFIG)                      : "",
      "plugin.scan.classpath"                                : "true"
    ]
  }

  private void waitForGroup(String service, String... tags) {
    new PollingConditions(timeout: 10).eventually {
      assert TEST_DATA_STREAMS_WRITER.getGroupsForService(service).any { it.tags.hasAllTags(tags) }
    }
  }

  private List<StatsGroup> waitForPathway(String topic, String group) {
    long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10)
    while (System.currentTimeMillis() < deadline) {
      List<StatsGroup> groups = TEST_DATA_STREAMS_WRITER.groups
      StatsGroup producer = groups.find {
        it.parentHash == 0 &&
        it.tags.hasAllTags("direction:out", "topic:" + topic, "type:kafka")
      }
      if (producer != null) {
        StatsGroup consumer = groups.find {
          it.parentHash == producer.hash &&
          it.tags.hasAllTags("direction:in", "group:" + group, "topic:" + topic, "type:kafka")
        }
        if (consumer != null) {
          return [producer, consumer]
        }
      }
      Thread.sleep(20)
    }
    throw new AssertionError("No matching data-stream pathway found for topic " + topic + " and group " + group)
  }

  @Override
  protected boolean isDataStreamsEnabled() {
    return true
  }
}
