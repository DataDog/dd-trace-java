package datadog.trace.bootstrap.otel.metrics.data;

import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.OBSERVABLE_COUNTER;

import datadog.logging.RatelimitedLogger;
import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentDescriptor;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentType;
import datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor;
import datadog.trace.bootstrap.otlp.metrics.OtlpDataPoint;
import datadog.trace.bootstrap.otlp.metrics.OtlpMetricVisitor;
import io.opentelemetry.api.common.Attributes;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Stores and aggregates metrics data for a given instrument. */
public final class OtelMetricStorage {
  private static final Logger LOGGER = LoggerFactory.getLogger(OtelMetricStorage.class);
  private static final RatelimitedLogger RATELIMITED_LOGGER =
      new RatelimitedLogger(LOGGER, 5, TimeUnit.MINUTES);

  private static final int UNSET_CARDINALITY_LIMIT = -1;

  /** The temporality preference, read on first use since it is a runtime setting. */
  private static volatile OtlpConfig.Temporality temporalityPreference;

  /** The cardinality limit, read on first use since it is a runtime setting. */
  private static volatile int cardinalityLimit = UNSET_CARDINALITY_LIMIT;

  private static final Attributes CARDINALITY_OVERFLOW =
      Attributes.builder().put("otel.metric.overflow", true).build();

  private static final Map<ClassLoader, BiConsumer<Object, OtlpAttributeVisitor>>
      ATTRIBUTE_READERS = Collections.synchronizedMap(new WeakHashMap<>());

  static {
    // reads the bootstrap OTel API's Attributes, used by every agent-side metric producer
    // (jmxfetch runtime metrics, otel.sdk.* self-monitoring); a copy of the shim injected into an
    // application class-loader registers its own reader for that loader's Attributes
    registerAttributeReader(
        Attributes.class.getClassLoader(),
        (attributes, visitor) ->
            ((Attributes) attributes)
                .forEach((a, v) -> visitor.visitAttribute(a.getType().ordinal(), a.getKey(), v)));
  }

  private final OtelInstrumentDescriptor descriptor;
  private final boolean resetOnCollect;
  private final boolean toggleRecordings;
  private final boolean forgetUnobserved;
  private final Function<Object, OtelAggregator> aggregatorSupplier;
  private volatile Recording currentRecording;

  // only used with DELTA temporality
  private Recording previousRecording;

  private OtelMetricStorage(
      OtelInstrumentDescriptor descriptor, Supplier<OtelAggregator> aggregatorSupplier) {
    this.descriptor = descriptor;
    this.resetOnCollect = shouldResetOnCollect(descriptor.getType());
    boolean observable = descriptor.getType().isObservable();
    // no need to toggle if not resetting on collect, or if it's an observable instrument
    // (observables are always invoked within the collect cycle, so no concurrent writers)
    this.toggleRecordings = resetOnCollect && !observable;
    // observables must forget attribute sets that their callback stopped reporting: doCollect
    // clears them all, doCollectAndReset removes the ones not reported in this collection
    this.forgetUnobserved = observable;
    this.aggregatorSupplier = unused -> aggregatorSupplier.get();
    this.currentRecording = new Recording();
    if (toggleRecordings) {
      this.previousRecording = new Recording();
    }
  }

  private static OtlpConfig.Temporality temporalityPreference() {
    OtlpConfig.Temporality preference = temporalityPreference;
    if (preference == null) {
      preference = Config.get().getOtlpMetricsConfig().temporalityPreference();
      temporalityPreference = preference;
    }
    return preference;
  }

  private static int cardinalityLimit() {
    int limit = cardinalityLimit;
    if (limit == UNSET_CARDINALITY_LIMIT) {
      limit = Config.get().getOtlpMetricsConfig().cardinalityLimit();
      cardinalityLimit = limit;
    }
    return limit;
  }

  /** Should storage reset on collect? (Depends on instrument type and temporality preference.) */
  private static boolean shouldResetOnCollect(OtelInstrumentType type) {
    switch (temporalityPreference()) {
      case DELTA:
        // gauges and up/down counters stay as cumulative
        return type == HISTOGRAM || type == COUNTER || type == OBSERVABLE_COUNTER;
      case LOWMEMORY:
        // observable counters, gauges, and up/down counters stay as cumulative
        return type == HISTOGRAM || type == COUNTER;
      case CUMULATIVE:
      default:
        return false;
    }
  }

  public static OtelMetricStorage newDoubleSumStorage(OtelInstrumentDescriptor descriptor) {
    return new OtelMetricStorage(descriptor, OtelDoubleSum::new);
  }

  public static OtelMetricStorage newDoubleValueStorage(OtelInstrumentDescriptor descriptor) {
    return new OtelMetricStorage(descriptor, OtelDoubleValue::new);
  }

  public static OtelMetricStorage newDoubleDeltaStorage(OtelInstrumentDescriptor descriptor) {
    return new OtelMetricStorage(descriptor, OtelDoubleDelta::new);
  }

  public static OtelMetricStorage newLongSumStorage(OtelInstrumentDescriptor descriptor) {
    return new OtelMetricStorage(descriptor, OtelLongSum::new);
  }

  public static OtelMetricStorage newLongValueStorage(OtelInstrumentDescriptor descriptor) {
    return new OtelMetricStorage(descriptor, OtelLongValue::new);
  }

  public static OtelMetricStorage newLongDeltaStorage(OtelInstrumentDescriptor descriptor) {
    return new OtelMetricStorage(descriptor, OtelLongDelta::new);
  }

  public static OtelMetricStorage newHistogramStorage(
      OtelInstrumentDescriptor descriptor, List<Double> bucketBoundaries) {
    return new OtelMetricStorage(descriptor, () -> new OtelHistogramSketch(bucketBoundaries));
  }

  public UTF8BytesString getInstrumentName() {
    return descriptor.getName();
  }

  public OtelInstrumentDescriptor getDescriptor() {
    return descriptor;
  }

  public void recordLong(long value, Object attributes) {
    if (toggleRecordings) {
      Recording recording = acquireRecordingForWrite();
      try {
        aggregator(recording.aggregators, attributes).recordLong(value);
      } finally {
        releaseRecordingAfterWrite(recording);
      }
    } else {
      // no need to hold writers back if we are not resetting metrics on collect
      aggregator(currentRecording.aggregators, attributes).recordLong(value);
    }
  }

  public void recordDouble(double value, Object attributes) {
    if (Double.isNaN(value)) {
      LOGGER.debug(
          "Instrument {} has recorded measurement Not-a-Number (NaN) value with attributes {}. Dropping measurement.",
          getInstrumentName(),
          attributes);
      return;
    }
    if (toggleRecordings) {
      Recording recording = acquireRecordingForWrite();
      try {
        aggregator(recording.aggregators, attributes).recordDouble(value);
      } finally {
        releaseRecordingAfterWrite(recording);
      }
    } else {
      // no need to hold writers back if we are not resetting metrics on collect
      aggregator(currentRecording.aggregators, attributes).recordDouble(value);
    }
  }

  private OtelAggregator aggregator(Map<Object, OtelAggregator> aggregators, Object attributes) {
    Objects.requireNonNull(attributes, "attributes");
    OtelAggregator aggregator = aggregators.get(attributes);
    if (null != aggregator) {
      return aggregator;
    }
    if (aggregators.size() >= cardinalityLimit()) {
      RATELIMITED_LOGGER.warn(
          "Instrument {} has exceeded the maximum allowed cardinality ({}).",
          descriptor.getName(),
          cardinalityLimit());
      attributes = CARDINALITY_OVERFLOW; // write data to overflow
    }
    return aggregators.computeIfAbsent(attributes, aggregatorSupplier);
  }

  public void collectMetric(OtlpMetricVisitor visitor) {
    if (resetOnCollect) {
      doCollectAndReset(visitor);
    } else {
      doCollect(visitor);
    }
  }

  public static void registerAttributeReader(
      ClassLoader cl, BiConsumer<Object, OtlpAttributeVisitor> reader) {
    ATTRIBUTE_READERS.put(cl, reader);
  }

  /**
   * Collects data points without resetting aggregator values.
   *
   * <p>Synchronous instruments keep their aggregators for future writes. Observable instruments
   * start the next collection empty, so attribute sets that their callback stops reporting are no
   * longer exported and free their cardinality slots, as the OTel SDK spec specifies for
   * asynchronous instruments.
   */
  private void doCollect(OtlpMetricVisitor visitor) {
    // no need to hold writers back if we are not resetting metrics on collect
    Map<Object, OtelAggregator> aggregators = currentRecording.aggregators;
    collectDataPoints(aggregators, visitor, OtelAggregator::collect);
    if (forgetUnobserved) {
      // safe without writer coordination: observables are only written by their callbacks,
      // which OtelMetricRegistry.collectScopedMetrics runs on the collecting thread before
      // collecting any storage
      aggregators.clear();
    }
  }

  /**
   * Collect data for DELTA temporality, resetting aggregators for future writes.
   *
   * <p>Each collect request toggles between two groups of aggregators: current / previous.
   */
  private void doCollectAndReset(OtlpMetricVisitor visitor) {

    // capture _current_ recording for collection, its aggregators will be reset at the end
    final Recording recording = currentRecording;

    if (toggleRecordings) {
      // publish fresh recording for new writers, using aggregators from _previous_ recording
      currentRecording = new Recording(previousRecording);

      // notify writers that the captured recording is about to be reset
      ACTIVITY.addAndGet(recording, RESET_PENDING);
      while (recording.activity > 1) {
        Thread.yield(); // other threads are still writing to this recording
      }
    }

    Map<Object, OtelAggregator> aggregators = recording.aggregators;

    // callbacks have already run, so an empty observable aggregator was not reported in this
    // collection: remove it, so a series reported again later does not compute its delta
    // against a stale previous value. Otherwise avoid churn: only remove empty aggregators if
    // we're over cardinality.
    if (forgetUnobserved || aggregators.size() >= cardinalityLimit()) {
      aggregators.values().removeIf(OtelAggregator::isEmpty);
    }

    collectDataPoints(aggregators, visitor, OtelAggregator::collectAndReset);

    if (toggleRecordings) {
      previousRecording = recording;
    }
  }

  private void collectDataPoints(
      Map<Object, OtelAggregator> aggregators,
      OtlpMetricVisitor visitor,
      Function<OtelAggregator, OtlpDataPoint> collect) {
    BiConsumer<Object, OtlpAttributeVisitor> attributesReader = null;
    ClassLoader attributesClassLoader = null;

    for (Map.Entry<Object, OtelAggregator> entry : aggregators.entrySet()) {
      OtelAggregator aggregator = entry.getValue();
      if (!aggregator.isEmpty()) {
        Object attributes = entry.getKey();
        ClassLoader cl = attributes.getClass().getClassLoader();
        // avoid repeated lookups when attribute class-loader is same for all records
        if (attributesReader == null || cl != attributesClassLoader) {
          attributesReader = ATTRIBUTE_READERS.get(cl);
          attributesClassLoader = cl;
        }
        if (attributesReader != null) {
          attributesReader.accept(attributes, visitor);
        }
        visitor.visitDataPoint(collect.apply(aggregator));
      }
    }
  }

  private Recording acquireRecordingForWrite() {
    // busy loop to limit impact on caller
    while (true) {
      final Recording recording = currentRecording;
      // atomically notify collector of write activity and check state
      if ((ACTIVITY.addAndGet(recording, WRITER) & RESET_PENDING) == 0) {
        return recording;
      } else {
        // reset pending: rollback and check again for a fresh recording
        ACTIVITY.addAndGet(recording, -WRITER);
      }
    }
  }

  private void releaseRecordingAfterWrite(Recording recording) {
    ACTIVITY.addAndGet(recording, -WRITER);
  }

  static final AtomicIntegerFieldUpdater<Recording> ACTIVITY =
      AtomicIntegerFieldUpdater.newUpdater(Recording.class, "activity");

  // first activity bit indicates if this recording is about to be reset
  private static final int RESET_PENDING = 1;

  // the other activity bits indicate how many threads are writing to it
  private static final int WRITER = 2;

  static final class Recording {
    final Map<Object, OtelAggregator> aggregators;

    transient volatile int activity;

    Recording() {
      this.aggregators = new ConcurrentHashMap<>();
    }

    Recording(Recording previous) {
      this.aggregators = previous.aggregators;
    }
  }
}
