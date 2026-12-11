package datadog.trace.bootstrap.otel.logs.data;

import datadog.trace.api.Config;
import datadog.trace.bootstrap.otel.common.OtelInstrumentationScope;
import datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor;
import datadog.trace.bootstrap.otlp.logs.OtlpLogRecord;
import datadog.trace.bootstrap.otlp.logs.OtlpLogsVisitor;
import datadog.trace.bootstrap.otlp.logs.OtlpScopedLogsVisitor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;

/** Processes log records, grouping them by instrumentation scope. */
public final class OtelLogRecordProcessor {

  private static final Comparator<OtlpLogRecord> BY_SCOPE =
      Comparator.comparing(o -> o.instrumentationScope);

  private static final Map<ClassLoader, BiConsumer<Map<?, ?>, OtlpAttributeVisitor>>
      ATTRIBUTE_READERS = Collections.synchronizedMap(new WeakHashMap<>());

  private static final Object LOCK = new Object();

  /** Created on first use, since its queue and batch sizes are runtime settings. */
  private static volatile OtelLogRecordProcessor instance;

  /**
   * Returns the log record processor of the JVM, creating it on first use.
   *
   * @return the log record processor
   */
  public static OtelLogRecordProcessor get() {
    OtelLogRecordProcessor processor = instance;
    if (processor == null) {
      synchronized (LOCK) {
        processor = instance;
        if (processor == null) {
          processor = new OtelLogRecordProcessor();
          instance = processor;
        }
      }
    }
    return processor;
  }

  private final int maxQueueSize = Config.get().getOtlpLogsConfig().queueSize();
  private final int maxBatchSize = Config.get().getOtlpLogsConfig().batchSize();

  private final Queue<OtlpLogRecord> queue = new ArrayBlockingQueue<>(maxQueueSize);

  private final BlockingQueue<Boolean> logsReady = new ArrayBlockingQueue<>(1);
  private volatile int logsNeeded = Integer.MAX_VALUE;

  private volatile boolean shutdown;

  // read through the getters below by the OTel SDK self-monitoring metrics, when they are on
  private final LongAdder created = new LongAdder();
  private final LongAdder processed = new LongAdder();
  private final LongAdder queueFull = new LongAdder();
  private final LongAdder alreadyShutdown = new LongAdder();

  /** The maximum number of log records the queue holds. */
  public int queueCapacity() {
    return maxQueueSize;
  }

  /** The number of log records in the queue. */
  public int queueSize() {
    return queue.size();
  }

  /** The number of log records emitted so far, whatever then happened to them. */
  public long createdCount() {
    return created.sum();
  }

  /** The number of log records handed to the exporter so far. */
  public long processedCount() {
    return processed.sum();
  }

  /** The number of log records dropped so far because the queue was full. */
  public long queueFullCount() {
    return queueFull.sum();
  }

  /** The number of log records rejected so far because the processor was shut down. */
  public long alreadyShutdownCount() {
    return alreadyShutdown.sum();
  }

  /**
   * Queues a log record emitted through the OTel Logs API. Every emitted record arrives here once,
   * after the logger's own silent drops, so this is where records are counted as created.
   */
  public void addLog(OtlpLogRecord logRecord) {
    created.increment();
    if (shutdown) {
      alreadyShutdown.increment();
      return;
    }
    if (queue.offer(logRecord)) {
      // report when we have enough logs for the collector's needs
      if (queue.size() >= logsNeeded) {
        logsReady.offer(true);
      }
    } else {
      queueFull.increment();
    }
  }

  /**
   * Rejects log records added from now on. Records already queued stay queued for the exporter's
   * final batch; the exporter stops on its own schedule.
   */
  public void shutdown() {
    shutdown = true;
  }

  public void waitForLogs(OtlpLogsVisitor visitor, int intervalMillis) {
    long nextExportNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(intervalMillis);
    List<OtlpLogRecord> batch = new ArrayList<>(maxBatchSize);
    int batchSize = 0;

    while (true) {

      // attempt to collect enough logs to complete the batch
      OtlpLogRecord record;
      while (batchSize < maxBatchSize && (record = queue.poll()) != null) {
        batch.add(record);
        batchSize++;
      }

      // bail out if we have enough logs, or the interval has expired
      long waitNanos;
      if (batchSize >= maxBatchSize || (waitNanos = nextExportNanos - System.nanoTime()) <= 0) {
        break;
      }

      logsNeeded = maxBatchSize - batchSize; // declare what we need and wait
      try {
        if (queue.isEmpty()) {
          logsReady.poll(waitNanos, TimeUnit.NANOSECONDS);
        }
      } catch (InterruptedException ignore) {
        // don't set interrupt flag as we might then busy-loop, just return batch as-is
        break;
      } finally {
        logsNeeded = Integer.MAX_VALUE;
      }
    }

    if (batchSize > 0) {
      processed.add(batchSize); // counted at hand-off, like the OTel SDK before export
    }
    visitBatch(visitor, batch); // send what we have for this interval
  }

  private static void visitBatch(OtlpLogsVisitor visitor, List<OtlpLogRecord> batch) {
    batch.sort(BY_SCOPE);

    OtlpScopedLogsVisitor scopedVisitor = null;
    OtelInstrumentationScope currentScope = null;
    BiConsumer<Map<?, ?>, OtlpAttributeVisitor> attributesReader = null;
    ClassLoader attributesClassLoader = null;
    for (OtlpLogRecord logRecord : batch) {
      if (logRecord.instrumentationScope != currentScope) {
        currentScope = logRecord.instrumentationScope;
        scopedVisitor = visitor.visitScopedLogs(currentScope);
      }
      Map<?, ?> attributes = logRecord.attributes;
      if (!attributes.isEmpty()) {
        ClassLoader cl = getAttributesClassLoader(attributes);
        // avoid repeated lookups when attribute class-loader is same for all records
        if (attributesReader == null || cl != attributesClassLoader) {
          attributesReader = ATTRIBUTE_READERS.get(cl);
          attributesClassLoader = cl;
        }
        if (attributesReader != null) {
          attributesReader.accept(attributes, scopedVisitor);
        }
      }
      scopedVisitor.visitLogRecord(logRecord);
    }
  }

  private static ClassLoader getAttributesClassLoader(Map<?, ?> attributes) {
    // need to peek at the first key, as the map will be a JDK collection type
    return attributes.keySet().iterator().next().getClass().getClassLoader();
  }

  public static void registerAttributeReader(
      ClassLoader cl, BiConsumer<Map<?, ?>, OtlpAttributeVisitor> reader) {
    ATTRIBUTE_READERS.put(cl, reader);
  }
}
