package datadog.trace.core.otlp.sdk;

import static datadog.trace.bootstrap.otel.api.common.AttributeKey.longKey;
import static datadog.trace.bootstrap.otel.api.common.AttributeKey.stringKey;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.COUNTER;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.HISTOGRAM;
import static datadog.trace.bootstrap.otel.metrics.OtelInstrumentType.UP_DOWN_COUNTER;
import static java.util.Collections.emptyList;

import datadog.trace.api.Config;
import datadog.trace.bootstrap.otel.api.common.AttributeKey;
import datadog.trace.bootstrap.otel.api.common.Attributes;
import datadog.trace.bootstrap.otel.api.common.AttributesBuilder;
import datadog.trace.bootstrap.otel.logs.data.OtelLogRecordProcessor;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentBuilder;
import datadog.trace.bootstrap.otel.metrics.OtelInstrumentType;
import datadog.trace.bootstrap.otel.metrics.data.OtelMetricStorage;
import datadog.trace.common.writer.RemoteApi;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.core.DDSpan;
import datadog.trace.core.DDSpanContext;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.monitor.HealthMetrics.ProcessorDropReason;
import datadog.trace.core.monitor.OtelComponentId;
import datadog.trace.core.monitor.OtelExporterId;
import datadog.trace.core.monitor.OtelExporterId.Signal;
import datadog.trace.core.otlp.common.OtlpGrpcStatusException;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import javax.annotation.Nullable;

/**
 * {@link HealthMetrics} that records the OTel SDK self-monitoring metrics:
 *
 * <ul>
 *   <li>{@code otel.sdk.span.started}, split by parent origin, and {@code otel.sdk.span.live},
 *       which semantic conventions do not split by parent origin. The hot path only touches {@link
 *       LongAdder}s; observable instruments report the adders at collection.
 *   <li>{@code otel.sdk.exporter.<signal>.inflight}, {@code .exported} and {@code
 *       otel.sdk.exporter.operation.duration}, modeled on the OTel Java SDK's {@code
 *       SemConvExporterMetrics}, one series per {@link OtelExporterId}.
 *   <li>{@code otel.sdk.metric_reader.collection.duration}, one series per reader {@link
 *       OtelComponentId}.
 *   <li>{@code otel.sdk.processor.span.queue.size} and {@code otel.sdk.processor.span.processed},
 *       for the tracer's span processor ({@code datadog_trace_processor/0}). {@code queue.size} is
 *       the spans held in the writers' span budgets, read at collection; it includes sampled-out
 *       spans waiting for serialization, which {@code processed} does not count. It is not reported
 *       when no writer has a budget ({@code ENSURE_TRACE}, or a budget of 0). {@code
 *       queue.capacity} is not reported: the budget is an admission threshold that usage can
 *       exceed, not a maximum. {@code processed} counts spans, on the hot path through {@link
 *       LongAdder}s. A {@code MultiWriter} gives every trace to each of its writers, so only one of
 *       them reports to these two metrics.
 *   <li>{@code otel.sdk.log.created}, and {@code otel.sdk.processor.log.queue.capacity}, {@code
 *       .queue.size} and {@code otel.sdk.processor.log.processed} for the OTLP log exporter's log
 *       record processor ({@code batching_log_processor/0}), read at collection from the
 *       processor's own counts. Registered only when OTel logs are exported over OTLP, so other
 *       JVMs don't report a log pipeline that never runs.
 * </ul>
 *
 * Every other callback stays a no-op.
 */
final class OtelHealthMetrics extends HealthMetrics {
  static final AttributeKey<String> PARENT_ORIGIN = stringKey("otel.span.parent.origin");
  static final AttributeKey<String> COMPONENT_TYPE = stringKey("otel.component.type");
  static final AttributeKey<String> COMPONENT_NAME = stringKey("otel.component.name");
  static final AttributeKey<String> ERROR_TYPE = stringKey("error.type");
  static final AttributeKey<String> SERVER_ADDRESS = stringKey("server.address");
  static final AttributeKey<Long> SERVER_PORT = longKey("server.port");
  static final AttributeKey<Long> HTTP_STATUS_CODE = longKey("http.response.status_code");
  static final AttributeKey<String> RPC_STATUS_CODE = stringKey("rpc.status_code");

  /** The gRPC status name of a successful call. */
  static final String GRPC_OK = OtlpGrpcStatusException.statusName(0);

  /**
   * Indexed by {@link DDSpanContext#getParentOrigin()}, as is the {@code started} adder array;
   * {@code OtelHealthMetricsTest} checks every {@code PARENT_ORIGIN_*} constant maps here.
   */
  static final Attributes[] ORIGINS = {
    Attributes.of(PARENT_ORIGIN, "none"),
    Attributes.of(PARENT_ORIGIN, "local"),
    Attributes.of(PARENT_ORIGIN, "remote")
  };

  /**
   * The tracer's span processor. One per JVM, like this sink: a {@code MultiWriter}, such as the
   * one LLM Observability sets up next to the agent writer, lets only one of its writers report it.
   */
  static final OtelComponentId PROCESSOR = OtelComponentId.next("datadog_trace_processor");

  static final Attributes PROCESSOR_ATTRIBUTES = componentAttributes(PROCESSOR).build();

  private static final String SPAN_STARTED = "otel.sdk.span.started";
  private static final String SPAN_LIVE = "otel.sdk.span.live";
  private static final String SPAN_PROCESSED = "otel.sdk.processor.span.processed";
  private static final String SPAN_QUEUE_SIZE = "otel.sdk.processor.span.queue.size";
  private static final String SPANS = "{span}";

  private static final String SPAN_PROCESSED_DESCRIPTION =
      "The number of spans for which the processing has finished, either successful or failed.";

  private static final String LOG_PROCESSOR = "batching_log_processor";
  private static final String LOG_PROCESSED = "otel.sdk.processor.log.processed";
  private static final String LOG_RECORDS = "{log_record}";
  private static final String LOG_PROCESSED_DESCRIPTION =
      "The number of log records for which the processing has finished, either successful or"
          + " failed.";

  /**
   * One per JVM: the observables read these adders, and a second set would double-report. Declared
   * after the attribute constants, so they exist before the constructor registers the observables.
   */
  static final OtelHealthMetrics INSTANCE = new OtelHealthMetrics();

  final LongAdder[] started = {new LongAdder(), new LongAdder(), new LongAdder()};
  private final LongAdder live = new LongAdder();
  private final LongAdder processedOk = new LongAdder();
  private final LongAdder processedQueueFull = new LongAdder();
  private final LongAdder processedAlreadyShutdown = new LongAdder();

  /** The span budgets of the writers, read at collection for the span processor's queue size. */
  private volatile SpanBudget[] spanBudgets = new SpanBudget[0];

  private final Map<Signal, ExportInstruments> exports = new EnumMap<>(Signal.class);
  private final OtelMetricStorage exportDuration;
  private final OtelMetricStorage collectionDuration;

  private OtelHealthMetrics() {
    for (int i = 0; i < ORIGINS.length; i++) {
      observe(
          SPAN_STARTED,
          COUNTER,
          SPANS,
          "The number of created spans.",
          ORIGINS[i],
          started[i]::sum);
    }
    observe(
        SPAN_LIVE,
        UP_DOWN_COUNTER,
        SPANS,
        "The number of created spans with recording=true for which the end operation has not"
            + " been called yet.",
        Attributes.empty(),
        live::sum);
    observe(
        SPAN_PROCESSED,
        COUNTER,
        SPANS,
        SPAN_PROCESSED_DESCRIPTION,
        PROCESSOR_ATTRIBUTES,
        processedOk::sum);
    observe(
        SPAN_PROCESSED,
        COUNTER,
        SPANS,
        SPAN_PROCESSED_DESCRIPTION,
        withErrorType(PROCESSOR_ATTRIBUTES, "queue_full"),
        processedQueueFull::sum);
    observe(
        SPAN_PROCESSED,
        COUNTER,
        SPANS,
        SPAN_PROCESSED_DESCRIPTION,
        withErrorType(PROCESSOR_ATTRIBUTES, "already_shutdown"),
        processedAlreadyShutdown::sum);
    OtelMetricStorage queueSize =
        observableStorage(
            SPAN_QUEUE_SIZE,
            UP_DOWN_COUNTER,
            SPANS,
            "The number of spans in the queue of a given instance of an SDK span processor.");
    OtelSdkRegistry.observe(() -> {
      SpanBudget[] budgets = spanBudgets;
      if (budgets.length > 0) {
        queueSize.recordLong(queuedSpans(budgets), PROCESSOR_ATTRIBUTES);
      }
    });
    if (Config.get().isOtlpLogsExportEnabled()) {
      observeLogProcessor(OtelLogRecordProcessor.INSTANCE);
    }
    exports.put(Signal.SPAN, new ExportInstruments("span", "{span}", "spans"));
    exports.put(Signal.LOG, new ExportInstruments("log", "{log_record}", "log records"));
    exports.put(
        Signal.METRIC_DATA_POINT,
        new ExportInstruments("metric_data_point", "{data_point}", "metric data points"));
    exportDuration =
        OtelSdkRegistry.storage(
            OtelInstrumentBuilder.ofDoubles("otel.sdk.exporter.operation.duration", HISTOGRAM),
            false,
            "The duration of exporting a batch of telemetry records.",
            "s",
            // no bucket boundaries: a single bucket with count, sum, min and max
            descriptor -> OtelMetricStorage.newHistogramStorage(descriptor, emptyList()));
    collectionDuration =
        OtelSdkRegistry.storage(
            OtelInstrumentBuilder.ofDoubles(
                "otel.sdk.metric_reader.collection.duration", HISTOGRAM),
            false,
            "The duration of the collect operation of the metric reader.",
            "s",
            descriptor -> OtelMetricStorage.newHistogramStorage(descriptor, emptyList()));
  }

  @Override
  public void onCreateSpan(DDSpan span) {
    started[span.spanContext().getParentOrigin()].increment();
    live.increment();
  }

  /** Called when the span ends, so a phased-finish span leaves {@code live} before publish. */
  @Override
  public void onEndSpan() {
    live.decrement();
  }

  /**
   * Adds a writer's span budget to {@code otel.sdk.processor.span.queue.size}. Unlimited budgets
   * count nothing, so they are ignored.
   */
  @Override
  public synchronized void onSpanBudget(SpanBudget spanBudget) {
    if (spanBudget.isUnlimited()) {
      return;
    }
    SpanBudget[] budgets = Arrays.copyOf(spanBudgets, spanBudgets.length + 1);
    budgets[budgets.length - 1] = spanBudget;
    spanBudgets = budgets;
  }

  /**
   * Removes a writer's span budget from {@code otel.sdk.processor.span.queue.size} when:
   *
   * <ul>
   *   <li>the writer closes: after a failed final flush its spans are never released;
   *   <li>a {@code MultiWriter} stops it reporting the span processor: it holds copies of traces
   *       another writer reports.
   * </ul>
   *
   * Removes one registration, by identity; an unregistered budget is ignored.
   */
  @Override
  public synchronized void onSpanBudgetClosed(SpanBudget spanBudget) {
    SpanBudget[] budgets = spanBudgets;
    for (int i = 0; i < budgets.length; i++) {
      if (budgets[i] == spanBudget) {
        SpanBudget[] remaining = new SpanBudget[budgets.length - 1];
        System.arraycopy(budgets, 0, remaining, 0, i);
        System.arraycopy(budgets, i + 1, remaining, i, budgets.length - i - 1);
        spanBudgets = remaining;
        return;
      }
    }
  }

  @Override
  public void onProcessorSpans(int spanCount, @Nullable ProcessorDropReason dropReason) {
    if (dropReason == null) {
      processedOk.add(spanCount);
    } else if (dropReason == ProcessorDropReason.QUEUE_FULL) {
      processedQueueFull.add(spanCount);
    } else {
      processedAlreadyShutdown.add(spanCount);
    }
  }

  /**
   * Registers {@code otel.sdk.log.created} and the instruments of the log record processor, a
   * JVM-wide singleton read directly at collection: its counts live in otel-bootstrap, which can't
   * reach this sink. Every emitted record reaches the processor, so it counts creations too.
   */
  private static void observeLogProcessor(OtelLogRecordProcessor processor) {
    observe(
        "otel.sdk.log.created",
        COUNTER,
        LOG_RECORDS,
        "The number of logs submitted to enabled SDK Loggers.",
        Attributes.empty(),
        processor::createdCount);
    Attributes component = componentAttributes(OtelComponentId.next(LOG_PROCESSOR)).build();
    observe(
        "otel.sdk.processor.log.queue.capacity",
        UP_DOWN_COUNTER,
        LOG_RECORDS,
        "The maximum number of log records the queue of a given instance of an SDK Log Record"
            + " processor can hold.",
        component,
        processor::queueCapacity);
    observe(
        "otel.sdk.processor.log.queue.size",
        UP_DOWN_COUNTER,
        LOG_RECORDS,
        "The number of log records in the queue of a given instance of an SDK log processor.",
        component,
        processor::queueSize);
    observe(
        LOG_PROCESSED,
        COUNTER,
        LOG_RECORDS,
        LOG_PROCESSED_DESCRIPTION,
        component,
        processor::processedCount);
    observe(
        LOG_PROCESSED,
        COUNTER,
        LOG_RECORDS,
        LOG_PROCESSED_DESCRIPTION,
        withErrorType(component, "queue_full"),
        processor::queueFullCount);
    observe(
        LOG_PROCESSED,
        COUNTER,
        LOG_RECORDS,
        LOG_PROCESSED_DESCRIPTION,
        withErrorType(component, "already_shutdown"),
        processor::alreadyShutdownCount);
  }

  /** The spans the writers hold between publish and serialization, summed over their budgets. */
  private static long queuedSpans(SpanBudget[] budgets) {
    long used = 0;
    for (SpanBudget budget : budgets) {
      used += budget.used();
    }
    return used;
  }

  @Override
  public boolean recordsExports() {
    return true;
  }

  @Override
  public void onExportStart(OtelExporterId exporter, long itemCount) {
    exports.get(exporter.signal()).inflight.recordLong(itemCount, baseAttributes(exporter));
  }

  /**
   * Records the finished export. {@code error.type} is the gRPC status name for a gRPC status
   * failure, {@code timeout} or the exception class name for other exceptions (see {@link
   * ErrorTypes}), the HTTP status code for a non-success response, and {@code _OTHER} otherwise.
   *
   * <p>An OTLP partial success counts its rejected items, bounded by {@code itemCount}, as {@code
   * exported} with {@code error.type=rejected} and the rest without, and its duration carries
   * {@code error.type=rejected} along with the status code.
   */
  @Override
  public void onExportEnd(
      OtelExporterId exporter,
      long itemCount,
      long durationNanos,
      @Nullable RemoteApi.Response response,
      @Nullable Throwable error) {
    ExportInstruments instruments = exports.get(exporter.signal());
    Attributes base = baseAttributes(exporter);
    instruments.inflight.recordLong(-itemCount, base);

    if (error == null && response != null && !response.success()) {
      error = response.exception().orElse(null);
    }
    String errorType = null;
    String grpcStatus = null;
    // kept for a failure on the response too, such as an oversized body
    int httpStatus = response == null ? 0 : response.status().orElse(0);
    long errorItems = itemCount; // items counted under error.type
    if (error instanceof OtlpGrpcStatusException) {
      grpcStatus = ((OtlpGrpcStatusException) error).statusName();
      errorType = grpcStatus;
    } else if (error != null) {
      errorType = ErrorTypes.fromException(error);
    } else if (response == null) {
      errorType = ErrorTypes.OTHER;
    } else {
      if (response.success()) {
        if (exporter.grpc()) {
          grpcStatus = GRPC_OK;
        }
        errorItems = 0;
        if (response.rejected() > 0) {
          errorType = ErrorTypes.REJECTED;
          // a buggy receiver or proxy can over-report, and uncounted payloads have itemCount 0
          errorItems = Math.min(response.rejected(), itemCount);
        }
      } else {
        errorType = httpStatus > 0 ? Integer.toString(httpStatus) : ErrorTypes.OTHER;
      }
    }

    Attributes outcome =
        errorType == null ? base : base.toBuilder().put(ERROR_TYPE, errorType).build();
    long acceptedItems = itemCount - errorItems;
    if (acceptedItems > 0 || errorType == null) {
      instruments.exported.recordLong(acceptedItems, base);
    }
    // a failure counts even with no items, as before; a rejection of nothing counted isn't a series
    if (errorType != null && (errorItems > 0 || !ErrorTypes.REJECTED.equals(errorType))) {
      instruments.exported.recordLong(errorItems, outcome);
    }
    if (exporter.grpc() && grpcStatus != null) {
      outcome = outcome.toBuilder().put(RPC_STATUS_CODE, grpcStatus).build();
    } else if (!exporter.grpc() && httpStatus > 0) {
      outcome = outcome.toBuilder().put(HTTP_STATUS_CODE, httpStatus).build();
    }
    exportDuration.recordDouble(durationNanos / 1e9, outcome);
  }

  /**
   * Records the collection, with {@code error.type} (see {@link ErrorTypes}) when it threw.
   * Failures inside observable callbacks are caught and logged by the callbacks, so they don't set
   * {@code error.type}.
   */
  @Override
  public void onMetricCollection(
      OtelComponentId reader, long durationNanos, @Nullable Throwable error) {
    AttributesBuilder attributes = componentAttributes(reader);
    if (error != null) {
      attributes.put(ERROR_TYPE, ErrorTypes.fromException(error));
    }
    collectionDuration.recordDouble(durationNanos / 1e9, attributes.build());
  }

  /**
   * {@code otel.component.*}, plus {@code server.*} when the destination is known. Built per call
   * rather than cached: exports are infrequent, and the sink keeps no per-exporter state.
   */
  private static Attributes baseAttributes(OtelExporterId exporter) {
    AttributesBuilder builder = componentAttributes(exporter.component());
    String serverAddress = exporter.serverAddress();
    if (serverAddress != null) {
      builder.put(SERVER_ADDRESS, serverAddress);
      builder.put(SERVER_PORT, exporter.serverPort());
    }
    return builder.build();
  }

  private static AttributesBuilder componentAttributes(OtelComponentId component) {
    return Attributes.builder()
        .put(COMPONENT_TYPE, component.type())
        .put(COMPONENT_NAME, component.name());
  }

  /**
   * Records one series, {@code value} with {@code attributes}, on each collection, 0 included: a
   * skipped observable series is dropped, and when it returns, a delta export would report its
   * whole cumulative count. Instruments registered again with the same name share one storage.
   */
  private static void observe(
      String name,
      OtelInstrumentType type,
      String unit,
      String description,
      Attributes attributes,
      LongSupplier value) {
    OtelMetricStorage storage = observableStorage(name, type, unit, description);
    OtelSdkRegistry.observe(() -> storage.recordLong(value.getAsLong(), attributes));
  }

  /** Registers (or returns the already registered) storage of an observable long instrument. */
  private static OtelMetricStorage observableStorage(
      String name, OtelInstrumentType type, String unit, String description) {
    return OtelSdkRegistry.storage(
        OtelInstrumentBuilder.ofLongs(name, type),
        true,
        description,
        unit,
        OtelMetricStorage::newLongDeltaStorage);
  }

  /** A component's attributes plus {@code error.type}. */
  private static Attributes withErrorType(Attributes component, String errorType) {
    return component.toBuilder().put(ERROR_TYPE, errorType).build();
  }

  /** The {@code inflight} and {@code exported} instruments of one signal. */
  private static final class ExportInstruments {
    final OtelMetricStorage inflight;
    final OtelMetricStorage exported;

    ExportInstruments(String signal, String unit, String items) {
      String prefix = "otel.sdk.exporter." + signal;
      inflight =
          OtelSdkRegistry.storage(
              OtelInstrumentBuilder.ofLongs(prefix + ".inflight", UP_DOWN_COUNTER),
              false,
              "The number of "
                  + items
                  + " which were passed to the exporter, but that have not been exported yet"
                  + " (neither successful, nor failed).",
              unit,
              OtelMetricStorage::newLongSumStorage);
      exported =
          OtelSdkRegistry.storage(
              OtelInstrumentBuilder.ofLongs(prefix + ".exported", COUNTER),
              false,
              "The number of "
                  + items
                  + " for which the export has finished, either successful"
                  + " or failed.",
              unit,
              OtelMetricStorage::newLongSumStorage);
    }
  }
}
