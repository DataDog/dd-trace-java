package datadog.trace.core.datastreams;

import static datadog.communication.ddagent.DDAgentFeaturesDiscovery.V01_DATASTREAMS_ENDPOINT;
import static datadog.trace.api.DDTags.PATHWAY_HASH;
import static datadog.trace.api.datastreams.DataStreamsContext.fromTags;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.create;
import static datadog.trace.api.datastreams.DataStreamsTags.createManual;
import static datadog.trace.api.datastreams.DataStreamsTransactionExtractor.MAX_NUM_EXTRACTORS;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.util.AgentThreadFactory.AgentThread.DATA_STREAMS_MONITORING;
import static datadog.trace.util.AgentThreadFactory.THREAD_JOIN_TIMOUT_MS;
import static datadog.trace.util.AgentThreadFactory.newAgentThread;

import datadog.common.queue.Queues;
import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.context.propagation.Propagator;
import datadog.trace.api.Config;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.datastreams.Backlog;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.DataStreamsTransactionExtractor;
import datadog.trace.api.datastreams.InboxItem;
import datadog.trace.api.datastreams.KafkaConfigReport;
import datadog.trace.api.datastreams.NoopPathwayContext;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.datastreams.SchemaRegistryUsage;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.api.datastreams.TransactionInfo;
import datadog.trace.api.experimental.DataStreamsContextCarrier;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.time.TimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.common.metrics.EventListener;
import datadog.trace.common.metrics.OkHttpSink;
import datadog.trace.common.metrics.Sink;
import datadog.trace.core.DDSpan;
import datadog.trace.core.DDTraceCoreInfo;
import datadog.trace.util.AgentTaskScheduler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jctools.queues.MessagePassingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultDataStreamsMonitoring implements DataStreamsMonitoring, EventListener {
  private static final Logger log = LoggerFactory.getLogger(DefaultDataStreamsMonitoring.class);

  static final long FEATURE_CHECK_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(5);
  static final long TRANSACTION_WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  static final int CHECKPOINT_LIMIT_WARN_THRESHOLD = TransactionInfo.MAX_CHECKPOINTS - 16;
  static final long MAX_TRANSACTION_CONTAINER_SIZE = 1024 * 512;
  private static final String TRANSACTION_BUCKET_KEY = "";

  private static final StatsPoint REPORT =
      new StatsPoint(DataStreamsTags.EMPTY, 0, 0, 0, 0, 0, 0, 0, null);
  private static final StatsPoint POISON_PILL =
      new StatsPoint(DataStreamsTags.EMPTY, 0, 0, 0, 0, 0, 0, 0, null);

  private final Map<Long, Map<String, StatsBucket>> timeToBucket = new HashMap<>();
  private final MessagePassingQueue<InboxItem> inbox = Queues.mpscArrayQueue(1024);
  private final DatastreamsPayloadWriter payloadWriter;
  private final DDAgentFeaturesDiscovery features;
  private final TimeSource timeSource;
  private final Supplier<TraceConfig> traceConfigSupplier;
  private final long bucketDurationNanos;
  private final Thread thread;
  private final DataStreamsPropagator propagator;
  private AgentTaskScheduler.Scheduled<DefaultDataStreamsMonitoring> cancellation;
  private volatile long nextFeatureCheck;
  private volatile boolean supportsDataStreams = false;
  private volatile boolean agentSupportsDataStreams = false;
  private volatile boolean configSupportsDataStreams = false;
  private static final ThreadLocal<String> serviceNameOverride = new ThreadLocal<>();

  // contains a list of active extractors by type. Thread-safe via volatile with immutable
  // snapshots.
  private volatile Map<DataStreamsTransactionExtractor.Type, List<DataStreamsTransactionExtractor>>
      extractorsByType;

  private List<DataStreamsTransactionExtractor> appliedExtractors;
  private final AtomicLong transactionsTracked = new AtomicLong();
  private final AtomicLong transactionsDroppedInboxFull = new AtomicLong();
  private final AtomicLong transactionsDroppedCheckpointLimit = new AtomicLong();
  private final AtomicLong transactionsDroppedUnsupported = new AtomicLong();
  private long lastWarnedTransactionDrops;
  private long nextTransactionDropWarn;
  private long nextCheckpointLimitWarn;
  private long lastLoggedTransactionsTracked = -1;

  public DefaultDataStreamsMonitoring(
      Config config,
      SharedCommunicationObjects sharedCommunicationObjects,
      TimeSource timeSource,
      Supplier<TraceConfig> traceConfigSupplier) {
    this(
        new OkHttpSink(
            sharedCommunicationObjects.agentHttpClient,
            sharedCommunicationObjects.agentUrl.toString(),
            V01_DATASTREAMS_ENDPOINT,
            false,
            true,
            Collections.emptyMap()),
        sharedCommunicationObjects.featuresDiscovery(config),
        timeSource,
        traceConfigSupplier,
        config);
  }

  public DefaultDataStreamsMonitoring(
      Sink sink,
      DDAgentFeaturesDiscovery features,
      TimeSource timeSource,
      Supplier<TraceConfig> traceConfigSupplier,
      Config config) {
    this(
        sink,
        features,
        timeSource,
        traceConfigSupplier,
        new MsgPackDatastreamsPayloadWriter(
            sink,
            config.getWellKnownTags(),
            DDTraceCoreInfo.VERSION,
            config.getPrimaryTag(),
            traceConfigSupplier),
        Config.get().getDataStreamsBucketDurationNanoseconds());
  }

  public DefaultDataStreamsMonitoring(
      Sink sink,
      DDAgentFeaturesDiscovery features,
      TimeSource timeSource,
      Supplier<TraceConfig> traceConfigSupplier,
      DatastreamsPayloadWriter payloadWriter,
      long bucketDurationNanos) {
    this.features = features;
    this.timeSource = timeSource;
    this.traceConfigSupplier = traceConfigSupplier;
    this.payloadWriter = payloadWriter;
    this.bucketDurationNanos = bucketDurationNanos;

    thread = newAgentThread(DATA_STREAMS_MONITORING, new InboxProcessor());
    sink.register(this);

    this.propagator = new DataStreamsPropagator(this, this.timeSource, serviceNameOverride);
    DataStreamsTags.setServiceNameOverride(serviceNameOverride);
  }

  @Override
  public void start() {
    checkDynamicConfig();
    cancellation =
        AgentTaskScheduler.get()
            .scheduleAtFixedRate(
                new ReportTask(),
                this,
                bucketDurationNanos,
                bucketDurationNanos,
                TimeUnit.NANOSECONDS);
    thread.start();
  }

  @Override
  public void add(StatsPoint statsPoint) {
    if (thread.isAlive()) {
      inbox.offer(statsPoint);
    }
  }

  @Override
  public void setProduceCheckpoint(String type, String target) {
    setProduceCheckpoint(type, target, DataStreamsContextCarrier.NoOp.INSTANCE, false);
  }

  @Override
  public void setThreadServiceName(String serviceName) {
    if (serviceName == null) {
      clearThreadServiceName();
      return;
    }

    serviceNameOverride.set(serviceName);
  }

  @Override
  public void clearThreadServiceName() {
    serviceNameOverride.remove();
  }

  @Override
  public void trackTransaction(String transactionId, String checkpointName) {
    if (transactionId == null || checkpointName == null) {
      return;
    }
    TransactionInfo transactionInfo =
        new TransactionInfo(transactionId, timeSource.getCurrentTimeNanos(), checkpointName);
    if (!transactionInfo.isValid()) {
      transactionsDroppedCheckpointLimit.incrementAndGet();
    } else if (inbox.offer(transactionInfo)) {
      transactionsTracked.incrementAndGet();
    } else {
      transactionsDroppedInboxFull.incrementAndGet();
    }
  }

  @Override
  public void trackTransaction(
      AgentSpan span,
      DataStreamsTransactionExtractor.Type extractorType,
      Object source,
      TransactionSourceReader sourceReader) {
    Map<DataStreamsTransactionExtractor.Type, List<DataStreamsTransactionExtractor>> extractors =
        extractorsByType;
    if (source == null || extractors == null) {
      return;
    }

    List<DataStreamsTransactionExtractor> extractorList = extractors.get(extractorType);
    if (extractorList == null) {
      return;
    }

    boolean supported = supportsDataStreams;
    for (DataStreamsTransactionExtractor extractor : extractorList) {
      String transactionId = sourceReader.readHeader(source, extractor.getValue());
      if (transactionId != null && !transactionId.isEmpty()) {
        if (!supported) {
          transactionsDroppedUnsupported.incrementAndGet();
          continue;
        }
        trackTransaction(transactionId, extractor.getName());

        span.setTag(Tags.DSM_TRANSACTION_ID, transactionId);
        span.setTag(Tags.DSM_TRANSACTION_CHECKPOINT, extractor.getName());
      }
    }
  }

  @Override
  public String getThreadServiceName() {
    return serviceNameOverride.get();
  }

  @Override
  public PathwayContext newPathwayContext() {
    if (configSupportsDataStreams) {
      return new DefaultPathwayContext(timeSource, getThreadServiceName());
    } else {
      return NoopPathwayContext.INSTANCE;
    }
  }

  @Override
  public Propagator propagator() {
    return this.propagator;
  }

  @Override
  public void mergePathwayContextIntoSpan(AgentSpan span, DataStreamsContextCarrier carrier) {
    if (span instanceof DDSpan) {
      DefaultPathwayContext pathwayContext =
          DefaultPathwayContext.extract(
              carrier,
              DataStreamsContextCarrierAdapter.INSTANCE,
              this.timeSource,
              getThreadServiceName());
      ((DDSpan) span).spanContext().mergePathwayContext(pathwayContext);
    }
  }

  @Override
  public void trackBacklog(DataStreamsTags tags, long value) {
    // With Data Streams off the inbox would only drop it
    if (!traceConfigSupplier.get().isDataStreamsEnabled()) {
      return;
    }
    // hash here rather than on the inbox thread, which also processes checkpoints and flushes
    tags.getHash();
    inbox.offer(new Backlog(tags, value, timeSource.getCurrentTimeNanos(), getThreadServiceName()));
  }

  @Override
  public void reportSchemaRegistryUsage(
      String topic,
      String clusterId,
      int schemaId,
      boolean isSuccess,
      boolean isKey,
      String operation) {
    // With Data Streams off the inbox would only drop it
    if (!traceConfigSupplier.get().isDataStreamsEnabled()) {
      return;
    }
    inbox.offer(
        new SchemaRegistryUsage(
            topic,
            clusterId,
            schemaId,
            isSuccess,
            isKey,
            operation,
            timeSource.getCurrentTimeNanos(),
            getThreadServiceName()));
  }

  @Override
  public void reportKafkaConfig(
      String type, String kafkaClusterId, String consumerGroup, Map<String, String> config) {
    inbox.offer(
        new KafkaConfigReport(
            type,
            kafkaClusterId,
            consumerGroup,
            config,
            timeSource.getCurrentTimeNanos(),
            getThreadServiceName()));
  }

  @Override
  public void reportKafkaConsumerGroupMember(
      String kafkaClusterId,
      String consumerGroup,
      String memberId,
      int generationId,
      String memberProtocol) {
    inbox.offer(
        new KafkaConfigReport(
            "kafka_consumer",
            kafkaClusterId,
            consumerGroup,
            memberId,
            generationId,
            memberProtocol,
            Collections.<String, String>emptyMap(),
            timeSource.getCurrentTimeNanos(),
            getThreadServiceName()));
  }

  @Override
  public void setCheckpoint(AgentSpan span, DataStreamsContext context) {
    PathwayContext pathwayContext = span.spanContext().getPathwayContext();
    if (pathwayContext != null) {
      pathwayContext.setCheckpoint(context, this::add);
      long pathwayHash = pathwayContext.getHash();
      if (pathwayHash != 0) {
        span.setTag(PATHWAY_HASH, Long.toUnsignedString(pathwayHash));
      }
    }
  }

  @Override
  public void setConsumeCheckpoint(String type, String source, DataStreamsContextCarrier carrier) {
    setConsumeCheckpoint(type, source, carrier, true);
  }

  public void setConsumeCheckpoint(
      String type, String source, DataStreamsContextCarrier carrier, Boolean isManual) {
    if (type == null || type.isEmpty() || source == null || source.isEmpty()) {
      log.warn("setConsumeCheckpoint should be called with non-empty type and source");
      return;
    }

    AgentSpan span = activeSpan();
    if (span == null) {
      log.warn("SetConsumeCheckpoint is called with no active span");
      return;
    }
    mergePathwayContextIntoSpan(span, carrier);

    DataStreamsTags tags;
    if (isManual) {
      tags = createManual(type, INBOUND, source);
    } else {
      tags = create(type, INBOUND, source);
    }

    setCheckpoint(span, fromTags(tags));
  }

  public void setProduceCheckpoint(
      String type, String target, DataStreamsContextCarrier carrier, boolean manualCheckpoint) {
    if (type == null || type.isEmpty() || target == null || target.isEmpty()) {
      log.warn("SetProduceCheckpoint should be called with non-empty type and target");
      return;
    }

    AgentSpan span = activeSpan();
    if (span == null) {
      log.warn("SetProduceCheckpoint is called with no active span");
      return;
    }
    DataStreamsTags tags;
    if (manualCheckpoint) {
      tags = createManual(type, OUTBOUND, target);
    } else {
      tags = create(type, OUTBOUND, target);
    }

    DataStreamsContext dsmContext = fromTags(tags);
    this.propagator.inject(
        span.with(dsmContext), carrier, DataStreamsContextCarrierAdapter.INSTANCE);
  }

  @Override
  public void setProduceCheckpoint(String type, String target, DataStreamsContextCarrier carrier) {
    setProduceCheckpoint(type, target, carrier, true);
  }

  @Override
  public void close() {
    if (null != cancellation) {
      cancellation.cancel();
    }

    inbox.offer(POISON_PILL);
    try {
      thread.join(THREAD_JOIN_TIMOUT_MS);
    } catch (InterruptedException ignored) {
    }
  }

  private class InboxProcessor implements Runnable {

    private StatsBucket getStatsBucket(final long timestamp, final String serviceNameOverride) {
      long bucket = currentBucket(timestamp);
      Map<String, StatsBucket> statsBucketMap =
          timeToBucket.computeIfAbsent(bucket, startTime -> new HashMap<>(2));
      return statsBucketMap.computeIfAbsent(
          serviceNameOverride, s -> new StatsBucket(bucket, bucketDurationNanos));
    }

    @Override
    public void run() {

      if (features.getDataStreamsEndpoint() == null) {
        features.discoverIfOutdated();
      }

      agentSupportsDataStreams = features.supportsDataStreams();
      checkDynamicConfig();

      if (!configSupportsDataStreams) {
        log.debug("Data streams is disabled");
      } else if (!agentSupportsDataStreams) {
        log.debug("Data streams is disabled or not supported by agent");
      }

      nextFeatureCheck = timeSource.getCurrentTimeNanos() + FEATURE_CHECK_INTERVAL_NANOS;

      Thread currentThread = Thread.currentThread();
      while (!currentThread.isInterrupted()) {
        try {
          InboxItem payload = inbox.poll();
          if (payload == null) {
            Thread.sleep(10);
            continue;
          }

          // Acknowledge test resets even when Data Streams is disabled.
          if (payload instanceof ClearRequest) {
            timeToBucket.clear();
            ((ClearRequest) payload).countDown();
          } else if (payload == REPORT) {
            checkDynamicConfig();

            if (supportsDataStreams) {
              flush(timeSource.getCurrentTimeNanos());
            } else if (timeSource.getCurrentTimeNanos() >= nextFeatureCheck) {
              checkFeatures();
            }
            reportTransactionCounters();
          } else if (payload == POISON_PILL) {
            if (supportsDataStreams) {
              flush(Long.MAX_VALUE);
            }
            break;
          } else if (supportsDataStreams || refreshDynamicConfig()) {
            if (payload instanceof StatsPoint) {
              StatsPoint statsPoint = (StatsPoint) payload;
              StatsBucket statsBucket =
                  getStatsBucket(
                      statsPoint.getTimestampNanos(), statsPoint.getServiceNameOverride());
              statsBucket.addPoint(statsPoint);
            } else if (payload instanceof Backlog) {
              Backlog backlog = (Backlog) payload;
              StatsBucket statsBucket =
                  getStatsBucket(backlog.getTimestampNanos(), backlog.getServiceNameOverride());
              statsBucket.addBacklog(backlog);
            } else if (payload instanceof TransactionInfo) {
              TransactionInfo transactionInfo = (TransactionInfo) payload;
              long bucket = currentBucket(transactionInfo.getTimestamp());
              Map<String, StatsBucket> statsBucketMap =
                  timeToBucket.computeIfAbsent(bucket, startTime -> new HashMap<>(2));
              StatsBucket statsBucket =
                  statsBucketMap.computeIfAbsent(
                      TRANSACTION_BUCKET_KEY, s -> new StatsBucket(bucket, bucketDurationNanos));
              statsBucket.addTransaction(transactionInfo);
              // Flush the overflowing bucket immediately; scheduled flush() skips the current
              // window.
              if (statsBucket.getTransactions().getSize() >= MAX_TRANSACTION_CONTAINER_SIZE) {
                statsBucketMap.remove(TRANSACTION_BUCKET_KEY);
                if (statsBucketMap.isEmpty()) {
                  timeToBucket.remove(bucket);
                }
                log.debug("Flushing overflowing transaction bucket ({})", bucket);
                payloadWriter.writePayload(Collections.singletonList(statsBucket), "");
              }
            } else if (payload instanceof SchemaRegistryUsage) {
              SchemaRegistryUsage usage = (SchemaRegistryUsage) payload;
              StatsBucket statsBucket =
                  getStatsBucket(usage.getTimestampNanos(), usage.getServiceNameOverride());
              statsBucket.addSchemaRegistryUsage(usage);
            } else if (payload instanceof KafkaConfigReport) {
              KafkaConfigReport configReport = (KafkaConfigReport) payload;
              StatsBucket statsBucket =
                  getStatsBucket(
                      configReport.getTimestampNanos(), configReport.getServiceNameOverride());
              statsBucket.addKafkaConfig(configReport);
            }
          } else if (payload instanceof TransactionInfo) {
            transactionsDroppedUnsupported.incrementAndGet();
          }
        } catch (InterruptedException e) {
          currentThread.interrupt();
          break;
        } catch (Exception e) {
          log.debug("Error monitoring data streams", e);
        }
      }
    }
  }

  private long currentBucket(long timestampNanos) {
    return timestampNanos - (timestampNanos % bucketDurationNanos);
  }

  private void flush(long timestampNanos) {
    long currentBucket = currentBucket(timestampNanos);

    // stats are grouped by time buckets and service names
    Map<String, List<StatsBucket>> includedBuckets = new HashMap<>();
    Iterator<Map.Entry<Long, Map<String, StatsBucket>>> mapIterator =
        timeToBucket.entrySet().iterator();

    while (mapIterator.hasNext()) {
      Map.Entry<Long, Map<String, StatsBucket>> entry = mapIterator.next();
      if (entry.getKey() < currentBucket) {
        mapIterator.remove();
        for (Map.Entry<String, StatsBucket> buckets : entry.getValue().entrySet()) {
          if (!includedBuckets.containsKey(buckets.getKey())) {
            includedBuckets.put(buckets.getKey(), new LinkedList<>());
          }

          includedBuckets.get(buckets.getKey()).add(buckets.getValue());
        }
      }
    }

    if (!includedBuckets.isEmpty()) {
      for (Map.Entry<String, List<StatsBucket>> entry : includedBuckets.entrySet()) {
        if (!entry.getValue().isEmpty()) {
          log.debug("Flushing {} buckets ({})", entry.getValue(), entry.getKey());
          payloadWriter.writePayload(entry.getValue(), entry.getKey());
        }
      }
    }
  }

  @Override
  @VisibleForTesting
  public void clear() {
    if (!thread.isAlive() || Thread.currentThread() == thread) {
      timeToBucket.clear();
      return;
    }

    // Keep bucket mutations on the consumer, and wait for earlier writes before resetting the
    // writer.
    ClearRequest request = new ClearRequest();
    if (!inbox.offer(request)) {
      throw new IllegalStateException("Data streams inbox is full during reset");
    }
    try {
      if (!request.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out resetting data streams monitoring");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted resetting data streams monitoring", e);
    }
  }

  private static final class ClearRequest extends CountDownLatch implements InboxItem {
    private ClearRequest() {
      super(1);
    }
  }

  @VisibleForTesting
  public void report() {
    inbox.offer(REPORT);
  }

  @Override
  public void onEvent(EventType eventType, String message) {
    switch (eventType) {
      case DOWNGRADED:
        log.debug("Agent downgrade was detected");
        checkFeatures();
        break;
      case BAD_PAYLOAD:
        log.debug("bad metrics payload sent to trace agent: {}", message);
        break;
      case ERROR:
        log.debug("trace agent errored receiving metrics payload: {}", message);
        break;
      default:
    }
  }

  private synchronized void updateExtractorsFromConfig() {
    List<DataStreamsTransactionExtractor> extractors =
        traceConfigSupplier.get().getDataStreamsTransactionExtractors();
    if (extractorsByType != null && Objects.equals(extractors, appliedExtractors)) {
      return;
    }
    appliedExtractors = extractors;

    if (extractors == null || extractors.isEmpty()) {
      boolean hadExtractors = extractorsByType != null && !extractorsByType.isEmpty();
      extractorsByType = Collections.emptyMap();
      if (hadExtractors) {
        log.info("Cleared data streams transaction extractors");
      }
      return;
    }

    Map<DataStreamsTransactionExtractor.Type, List<DataStreamsTransactionExtractor>> newMap =
        new EnumMap<>(DataStreamsTransactionExtractor.Type.class);

    int count = Math.min(extractors.size(), MAX_NUM_EXTRACTORS);
    int newCheckpointNames = 0;
    for (int i = 0; i < count; i++) {
      DataStreamsTransactionExtractor extractor = extractors.get(i);
      List<DataStreamsTransactionExtractor> list =
          newMap.computeIfAbsent(extractor.getType(), k -> new ArrayList<>());
      list.add(extractor);
      if (!TransactionInfo.isCheckpointRegistered(extractor.getName())) {
        newCheckpointNames++;
      }
    }
    for (Map.Entry<DataStreamsTransactionExtractor.Type, List<DataStreamsTransactionExtractor>>
        entry : newMap.entrySet()) {
      entry.setValue(Collections.unmodifiableList(entry.getValue()));
    }

    extractorsByType = Collections.unmodifiableMap(newMap);
    log.info(
        "Loaded {} data streams transaction extractors: {}", count, extractors.subList(0, count));
    if (extractors.size() > MAX_NUM_EXTRACTORS) {
      log.warn(
          "Ignoring {} data streams transaction extractors over the limit of {}",
          extractors.size() - MAX_NUM_EXTRACTORS,
          MAX_NUM_EXTRACTORS);
    }
    int remaining = TransactionInfo.MAX_CHECKPOINTS - TransactionInfo.getCheckpointCount();
    if (newCheckpointNames > remaining) {
      log.warn(
          "Data streams transaction extractors use {} new checkpoint names but only {} of {} remain"
              + " for this process; transactions for the extra names will be dropped",
          newCheckpointNames,
          remaining,
          TransactionInfo.MAX_CHECKPOINTS);
    }
  }

  private void reportTransactionCounters() {
    long now = timeSource.getCurrentTimeNanos();
    long tracked = transactionsTracked.get();
    long inboxFull = transactionsDroppedInboxFull.get();
    long checkpointLimit = transactionsDroppedCheckpointLimit.get();
    long unsupported = transactionsDroppedUnsupported.get();
    long dropped = inboxFull + checkpointLimit + unsupported;

    if (tracked != lastLoggedTransactionsTracked && log.isDebugEnabled()) {
      lastLoggedTransactionsTracked = tracked;
      log.debug(
          "Data streams transaction counters: tracked={} droppedInboxFull={}"
              + " droppedCheckpointLimit={} droppedDataStreamsUnsupported={}",
          tracked,
          inboxFull,
          checkpointLimit,
          unsupported);
    }

    if (dropped > lastWarnedTransactionDrops && now - nextTransactionDropWarn >= 0) {
      lastWarnedTransactionDrops = dropped;
      nextTransactionDropWarn = now + TRANSACTION_WARN_INTERVAL_NANOS;
      log.warn(
          "Data streams transactions dropped: droppedInboxFull={} droppedCheckpointLimit={}"
              + " droppedDataStreamsUnsupported={} (tracked={})",
          inboxFull,
          checkpointLimit,
          unsupported,
          tracked);
    }

    int checkpoints = TransactionInfo.getCheckpointCount();
    if (checkpoints >= CHECKPOINT_LIMIT_WARN_THRESHOLD && now - nextCheckpointLimitWarn >= 0) {
      nextCheckpointLimitWarn = now + TRANSACTION_WARN_INTERVAL_NANOS;
      log.warn(
          "Data streams transaction checkpoint names: {} of {} used for this process; new names"
              + " beyond the limit are dropped until restart",
          checkpoints,
          TransactionInfo.MAX_CHECKPOINTS);
    }
  }

  @VisibleForTesting
  long getTransactionsTracked() {
    return transactionsTracked.get();
  }

  @VisibleForTesting
  long getTransactionsDroppedInboxFull() {
    return transactionsDroppedInboxFull.get();
  }

  @VisibleForTesting
  long getTransactionsDroppedCheckpointLimit() {
    return transactionsDroppedCheckpointLimit.get();
  }

  @VisibleForTesting
  long getTransactionsDroppedUnsupported() {
    return transactionsDroppedUnsupported.get();
  }

  private void checkDynamicConfig() {
    configSupportsDataStreams = traceConfigSupplier.get().isDataStreamsEnabled();
    updateSupportsDataStreams();
  }

  private void updateSupportsDataStreams() {
    supportsDataStreams = agentSupportsDataStreams && configSupportsDataStreams;
    updateExtractorsFromConfig();
  }

  /** Re-reads the live config so items enqueued right after a remote enable are not dropped. */
  private boolean refreshDynamicConfig() {
    checkDynamicConfig();
    return supportsDataStreams;
  }

  private void checkFeatures() {
    boolean oldValue = agentSupportsDataStreams;

    features.discoverIfOutdated();
    agentSupportsDataStreams = features.supportsDataStreams();
    if (oldValue && !agentSupportsDataStreams && configSupportsDataStreams) {
      log.info("Disabling data streams reporting because it is not supported by the agent");
    } else if (!oldValue && agentSupportsDataStreams && configSupportsDataStreams) {
      log.info("Agent upgrade detected. Enabling data streams because it is now supported");
    } else if (!oldValue && agentSupportsDataStreams && !configSupportsDataStreams) {
      log.info(
          "Agent upgrade detected. Not enabling data streams because it is disabled by config");
    }

    updateSupportsDataStreams();

    nextFeatureCheck = timeSource.getCurrentTimeNanos() + FEATURE_CHECK_INTERVAL_NANOS;
  }

  private static final class ReportTask
      implements AgentTaskScheduler.Task<DefaultDataStreamsMonitoring> {
    @Override
    public void run(DefaultDataStreamsMonitoring target) {
      target.report();
    }
  }
}
