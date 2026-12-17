package datadog.trace.common.metrics;

import static datadog.communication.ddagent.DDAgentFeaturesDiscovery.V06_METRICS_ENDPOINT;
import static datadog.trace.api.DDSpanTypes.RPC;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ENDPOINT;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_METHOD;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ROUTE;
import static datadog.trace.common.metrics.AggregateEntry.ERROR_TAG;
import static datadog.trace.common.metrics.AggregateEntry.TOP_LEVEL_TAG;
import static datadog.trace.common.metrics.SignalItem.ClearSignal.CLEAR;
import static datadog.trace.common.metrics.SignalItem.ReportSignal.REPORT;
import static datadog.trace.common.metrics.SignalItem.StopSignal.STOP;
import static datadog.trace.util.AgentThreadFactory.AgentThread.METRICS_AGGREGATOR;
import static datadog.trace.util.AgentThreadFactory.THREAD_JOIN_TIMOUT_MS;
import static datadog.trace.util.AgentThreadFactory.newAgentThread;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.common.queue.Queues;
import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.trace.api.Config;
import datadog.trace.api.TagLookup;
import datadog.trace.api.WellKnownTags;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags;
import datadog.trace.common.metrics.SignalItem.ReportSignal;
import datadog.trace.common.writer.ddagent.DDAgentApi;
import datadog.trace.core.CoreSpan;
import datadog.trace.core.DDTraceCoreInfo;
import datadog.trace.core.SpanKindFilter;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.otlp.metrics.OtlpStatsMetricWriter;
import datadog.trace.util.AgentTaskScheduler;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import org.jctools.queues.MessagePassingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ClientStatsAggregator
    implements MetricsAggregator, EventListener, TraceCapture.Capturer {

  private static final Logger log = LoggerFactory.getLogger(ClientStatsAggregator.class);

  private static final Map<String, String> DEFAULT_HEADERS =
      Collections.singletonMap(DDAgentApi.DATADOG_META_TRACER_VERSION, DDTraceCoreInfo.VERSION);

  private static final String SYNTHETICS_ORIGIN = "synthetics";

  private static final SpanKindFilter METRICS_ELIGIBLE_KINDS =
      SpanKindFilter.builder()
          .includeServer()
          .includeClient()
          .includeProducer()
          .includeConsumer()
          .build();

  private static final SpanKindFilter PEER_AGGREGATION_KINDS =
      SpanKindFilter.builder().includeClient().includeProducer().includeConsumer().build();

  private static final SpanKindFilter INTERNAL_KIND =
      SpanKindFilter.builder().includeInternal().build();

  // gRPC status-code source tags, probed in priority order on the OTLP export path
  private static final String[] GRPC_STATUS_CODE_KEYS = {
    InstrumentationTags.GRPC_STATUS_CODE, // "rpc.grpc.status_code"
    "grpc.code",
    "rpc.grpc.status.code",
    "grpc.status.code",
    "rpc.response.status_code",
  };

  private final Set<String> ignoredResources;
  private final Thread thread;
  private final MessagePassingQueue<InboxItem> inbox;

  /**
   * Experimental: the aggregator thread captures each counted span's stats fields, instead of the
   * finishing thread building a {@link SpanSnapshot} per span. The finishing thread keeps only the
   * error check that {@code forceKeep} needs. See {@link TraceCapture}.
   */
  private final boolean backgroundCapture =
      Boolean.getBoolean("dd.trace.experimental.stats.background.capture");

  /** Reused peer-tag values for background capture; touched only by the aggregator thread. */
  private String[] peerTagValuesBuffer = new String[0];

  /** Reused additional-tag values for background capture; aggregator thread only. */
  private final String[] additionalTagValuesBuffer;

  private final Sink sink;
  private final MetricWriter metricWriter;
  private final Aggregator aggregator;
  private final long reportingInterval;
  private final TimeUnit reportingIntervalTimeUnit;
  private final DDAgentFeaturesDiscovery features;
  private final HealthMetrics healthMetrics;
  // Aggregates per-cycle cardinality-block counts by tag name into a single rate-limited warn,
  // instead of warning per field on every reporting cycle. Aggregator-thread confined.
  private final CardinalityLimitReporter cardinalityLimitReporter = new CardinalityLimitReporter();
  private final AdditionalTagsSchema additionalTagsSchema;
  private final boolean includeEndpointInMetrics;
  private final boolean otlpStatsExportEnabled;

  /**
   * Cached peer-aggregation schema read by producer threads.
   *
   * <p>Producers read this reference once per trace and store it on each {@link SpanSnapshot}. They
   * do not inspect the schema's discovery state or rebuild it. The aggregator thread reconciles the
   * schema once per reporting cycle in {@link #resetCardinalityHandlers()}: if feature discovery
   * has a new state but the tag set is unchanged, it updates {@link PeerTagSchema#state} in-place
   * to preserve the warm cardinality handlers; otherwise it swaps in a freshly-built schema.
   *
   * <p>An empty schema (size 0) represents the "peer tags unconfigured" state; {@code null} only on
   * the bootstrap window before {@link #bootstrapPeerTagSchema()} runs on the first publish.
   *
   * <p>{@code volatile} so producer threads always see the latest replacement. The schema's own
   * internal mutable state (handlers, block counters, {@link PeerTagSchema#state}) is exercised
   * only on the aggregator thread.
   */
  private volatile PeerTagSchema cachedPeerTagSchema;

  /**
   * Previous peer-tag schema, kept until the next reporting cycle.
   *
   * <p>A producer may read the current schema just before the aggregator replaces it. If that
   * producer queues its {@link SpanSnapshot} after the current {@code REPORT} signal, the snapshot
   * will be processed during the next cycle and will still update the old schema's blocked-value
   * counters.
   *
   * <p>Keeping the old schema here allows the next reset to report those late counter updates
   * before the schema is discarded.
   *
   * <p>This field is accessed only by the aggregator thread, so it does not need to be volatile.
   */
  private PeerTagSchema previousPeerTagSchema;

  private volatile AgentTaskScheduler.Scheduled<?> cancellation;

  public ClientStatsAggregator(
      Config config,
      SharedCommunicationObjects sharedCommunicationObjects,
      HealthMetrics healthMetrics) {
    this(
        config.getWellKnownTags(),
        config.getMetricsIgnoredResources(),
        additionalTagsSchemaFrom(config),
        sharedCommunicationObjects.featuresDiscovery(config),
        healthMetrics,
        new OkHttpSink(
            sharedCommunicationObjects.agentHttpClient,
            sharedCommunicationObjects.agentUrl.toString(),
            V06_METRICS_ENDPOINT,
            config.isTracerMetricsBufferingEnabled(),
            false,
            DEFAULT_HEADERS),
        config.getTracerMetricsMaxAggregates(),
        config.getTracerMetricsMaxPending(),
        config.isTraceResourceRenamingEnabled());
  }

  /**
   * OTLP span-metrics export variant. Reuses the same span selection + DDSketch aggregation as the
   * native path, but emits via the injected {@link OtlpStatsMetricWriter} instead of msgpack. No
   * agent {@link Sink} is needed, so a {@link NoOpSink} satisfies the register()/backpressure
   * contract, and the reporting interval comes from {@code trace.stats.interval} (milliseconds).
   */
  public ClientStatsAggregator(
      Config config,
      SharedCommunicationObjects sharedCommunicationObjects,
      HealthMetrics healthMetrics,
      OtlpStatsMetricWriter metricWriter) {
    this(
        config.getMetricsIgnoredResources(),
        additionalTagsSchemaFrom(config),
        sharedCommunicationObjects.featuresDiscovery(config),
        healthMetrics,
        NoOpSink.INSTANCE,
        metricWriter,
        config.getTracerMetricsMaxAggregates(),
        config.getTracerMetricsMaxPending(),
        config.getTraceStatsInterval(),
        MILLISECONDS,
        true);
  }

  private static AdditionalTagsSchema additionalTagsSchemaFrom(Config config) {
    return AdditionalTagsSchema.from(
        config.getTraceStatsAdditionalTags(),
        config.getTraceStatsCardinalityLimit(
            "additional_tags", MetricCardinalityLimits.ADDITIONAL_TAG_VALUE),
        MetricCardinalityLimits.USE_BLOCKED_SENTINEL);
  }

  ClientStatsAggregator(
      WellKnownTags wellKnownTags,
      Set<String> ignoredResources,
      AdditionalTagsSchema additionalTagsSchema,
      DDAgentFeaturesDiscovery features,
      HealthMetrics healthMetric,
      Sink sink,
      int maxAggregates,
      int queueSize,
      boolean includeEndpointInMetrics) {
    this(
        wellKnownTags,
        ignoredResources,
        additionalTagsSchema,
        features,
        healthMetric,
        sink,
        maxAggregates,
        queueSize,
        10,
        SECONDS,
        includeEndpointInMetrics);
  }

  ClientStatsAggregator(
      WellKnownTags wellKnownTags,
      Set<String> ignoredResources,
      AdditionalTagsSchema additionalTagsSchema,
      DDAgentFeaturesDiscovery features,
      HealthMetrics healthMetric,
      Sink sink,
      int maxAggregates,
      int queueSize,
      long reportingInterval,
      TimeUnit timeUnit,
      boolean includeEndpointInMetrics) {
    this(
        ignoredResources,
        additionalTagsSchema,
        features,
        healthMetric,
        sink,
        new SerializingMetricWriter(
            wellKnownTags, sink, additionalTagsSchema.size() > 0, healthMetric),
        maxAggregates,
        queueSize,
        reportingInterval,
        timeUnit,
        includeEndpointInMetrics);
  }

  /** Test-only: defaults to no additional tags schema. */
  ClientStatsAggregator(
      Set<String> ignoredResources,
      DDAgentFeaturesDiscovery features,
      HealthMetrics healthMetric,
      Sink sink,
      MetricWriter metricWriter,
      int maxAggregates,
      int queueSize,
      long reportingInterval,
      TimeUnit timeUnit,
      boolean includeEndpointInMetrics) {
    this(
        ignoredResources,
        AdditionalTagsSchema.EMPTY,
        features,
        healthMetric,
        sink,
        metricWriter,
        maxAggregates,
        queueSize,
        reportingInterval,
        timeUnit,
        includeEndpointInMetrics);
  }

  ClientStatsAggregator(
      Set<String> ignoredResources,
      AdditionalTagsSchema additionalTagsSchema,
      DDAgentFeaturesDiscovery features,
      HealthMetrics healthMetric,
      Sink sink,
      MetricWriter metricWriter,
      int maxAggregates,
      int queueSize,
      long reportingInterval,
      TimeUnit timeUnit,
      boolean includeEndpointInMetrics) {
    this.ignoredResources = ignoredResources;
    this.additionalTagsSchema = additionalTagsSchema;
    this.additionalTagValuesBuffer = new String[additionalTagsSchema.size()];
    this.includeEndpointInMetrics = includeEndpointInMetrics;
    this.otlpStatsExportEnabled = metricWriter instanceof OtlpStatsMetricWriter;
    this.inbox = Queues.mpscArrayQueue(queueSize);
    this.features = features;
    this.healthMetrics = healthMetric;
    this.sink = sink;
    this.metricWriter = metricWriter;
    this.aggregator =
        new Aggregator(
            metricWriter,
            inbox,
            maxAggregates,
            reportingInterval,
            timeUnit,
            healthMetric,
            additionalTagsSchema,
            this::resetCardinalityHandlers,
            this);
    this.thread = newAgentThread(METRICS_AGGREGATOR, aggregator);
    this.reportingInterval = reportingInterval;
    this.reportingIntervalTimeUnit = timeUnit;
  }

  // ── visible for testing ─────────────────────────────────────────────────────
  // Expose the writer-selection outcome and reporting cadence so tests can assert
  // the native-vs-OTLP XOR choice without reflecting into private fields.

  boolean isOtlpStatsExportEnabled() {
    return otlpStatsExportEnabled;
  }

  long reportingInterval() {
    return reportingInterval;
  }

  TimeUnit reportingIntervalTimeUnit() {
    return reportingIntervalTimeUnit;
  }

  @VisibleForTesting
  Aggregator aggregator() {
    return aggregator;
  }

  @Override
  public void start() {
    sink.register(this);
    thread.start();
    cancellation =
        AgentTaskScheduler.get()
            .scheduleAtFixedRate(
                new ReportTask(),
                this,
                reportingInterval,
                reportingInterval,
                reportingIntervalTimeUnit);
    log.debug("started metrics aggregator");
  }

  private boolean statsExportEnabled() {
    return otlpStatsExportEnabled || features.supportsMetrics();
  }

  private boolean isMetricsEnabled() {
    // The discovery refresh only helps the native path.
    if (!otlpStatsExportEnabled && features.getMetricsEndpoint() == null) {
      features.discoverIfOutdated();
    }
    return statsExportEnabled();
  }

  @Override
  public boolean report() {
    boolean published;
    int attempts = 0;
    do {
      published = inbox.offer(REPORT);
      ++attempts;
    } while (!published && attempts < 10);
    if (!published) {
      log.debug("Skipped metrics reporting because the queue is full");
    }
    return published;
  }

  @Override
  public Future<Boolean> forceReport() {
    // Ensure the feature is enabled
    if (!isMetricsEnabled()) {
      return CompletableFuture.completedFuture(false);
    }
    // Wait for the thread to start
    while (cancellation == null || (cancellation.get() != null && !thread.isAlive())) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        return CompletableFuture.completedFuture(false);
      }
    }
    // Try to send the report signal
    ReportSignal reportSignal = new ReportSignal();
    boolean published = false;
    while (thread.isAlive() && !published) {
      published = inbox.offer(reportSignal);
      if (!published) {
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          log.debug("Failed to ask for report");
          break;
        }
      }
    }
    if (published) {
      return reportSignal.future;
    } else {
      return CompletableFuture.completedFuture(false);
    }
  }

  @Override
  public boolean publish(List<? extends CoreSpan<?>> trace) {
    boolean forceKeep = false;
    int counted = 0;
    if (statsExportEnabled()) {
      // Producer-side fast path: one volatile read and use whatever schema is currently cached.
      // The aggregator thread keeps this schema in sync with feature discovery in
      // resetCardinalityHandlers(). The only producer-side rebuild is the one-time bootstrap on
      // the first publish.
      PeerTagSchema peerTagSchema = cachedPeerTagSchema;
      if (peerTagSchema == null) {
        peerTagSchema = bootstrapPeerTagSchema();
      }
      // ignoredResources is fixed for the lifetime of the aggregator and typically empty; hoist the
      // check so the common case skips both the lookup and the getResourceName() call per span.
      final boolean hasIgnoredResources = !ignoredResources.isEmpty();
      int limit = trace.size();
      for (int i = 0; i < limit; i++) {
        CoreSpan<?> span = trace.get(i);
        boolean isTopLevel = span.isTopLevel();
        if (shouldComputeMetric(span, isTopLevel)) {
          if (hasIgnoredResources) {
            final CharSequence resourceName = span.getResourceName();
            if (resourceName != null && ignoredResources.contains(resourceName.toString())) {
              // skip publishing all children
              limit = i;
              break;
            }
          }
          counted++;
          if (backgroundCapture) {
            // force keep keys if there are errors; the aggregator thread captures the rest
            forceKeep |= span.getError() > 0;
          } else {
            forceKeep |= publish(span, isTopLevel, peerTagSchema);
          }
        }
      }
      if (backgroundCapture && counted > 0) {
        offerForCapture(trace, limit, peerTagSchema);
      }
      healthMetrics.onClientStatTraceComputed(counted, trace.size(), !forceKeep);
    }
    return forceKeep;
  }

  /** Posts a whole trace for the aggregator thread to capture; see {@link TraceCapture}. */
  private void offerForCapture(
      List<? extends CoreSpan<?>> trace, int limit, PeerTagSchema peerTagSchema) {
    if (inbox.size() >= inbox.capacity()
        || !inbox.offer(new TraceCapture(trace, limit, peerTagSchema))) {
      healthMetrics.onStatsInboxFull();
    }
  }

  // TraceCapture.Capturer: called only on the aggregator thread.

  @Override
  public boolean counts(CoreSpan<?> span, boolean isTopLevel) {
    return shouldComputeMetric(span, isTopLevel);
  }

  @Override
  public void capture(
      CoreSpan<?> span, boolean isTopLevel, PeerTagSchema peerTagSchema, SpanSnapshot into) {
    String[] peerBuffer = this.peerTagValuesBuffer;
    if (peerBuffer.length < peerTagSchema.size()) {
      this.peerTagValuesBuffer = peerBuffer = new String[peerTagSchema.size()];
    }
    fill(span, isTopLevel, peerTagSchema, into, peerBuffer, additionalTagValuesBuffer);
  }

  private boolean shouldComputeMetric(CoreSpan<?> span, boolean isTopLevel) {
    return (span.isMeasured() || isTopLevel || span.isKind(METRICS_ELIGIBLE_KINDS))
        && span.getLongRunningVersion()
            <= 0 // either not long-running or unpublished long-running span
        && span.getDurationNano() > 0;
  }

  private boolean publish(CoreSpan<?> span, boolean isTopLevel, PeerTagSchema peerTagSchema) {
    if (tagResults) {
      return publishEntry(span, isTopLevel, peerTagSchema);
    }
    boolean error = span.getError() > 0;
    // size() is approximate on jctools MPSC queues but good enough for a fast-path overflow check.
    if (inbox.size() >= inbox.capacity()) {
      healthMetrics.onStatsInboxFull();
      return error;
    }
    SpanSnapshot snapshot = new SpanSnapshot();
    fill(span, isTopLevel, peerTagSchema, snapshot, null, null);
    if (!inbox.offer(snapshot)) {
      healthMetrics.onStatsInboxFull();
    }
    // force keep keys if there are errors
    return error;
  }

  /**
   * Experimental: post each counted span as a {@link StatsEntry}, one {@link
   * datadog.trace.core.TagResult} capture whose derived tags are computed on the aggregator thread,
   * instead of a {@link SpanSnapshot} built here.
   */
  private final boolean tagResults = Boolean.getBoolean("dd.trace.experimental.stats.tag.results");

  private boolean publishEntry(CoreSpan<?> span, boolean isTopLevel, PeerTagSchema peerTagSchema) {
    boolean error = span.getError() > 0;
    if (inbox.size() >= inbox.capacity()) {
      healthMetrics.onStatsInboxFull();
      return error;
    }
    String spanKind = span.getSpanKindString();
    if (spanKind == null) {
      spanKind = "";
    }
    long tagAndDuration =
        span.getDurationNano() | (error ? ERROR_TAG : 0L) | (isTopLevel ? TOP_LEVEL_TAG : 0L);
    StatsEntry.Layout layout = layoutFor(peerTagSchemaFor(spanKind, peerTagSchema));
    if (!inbox.offer(new StatsEntry(span, layout, spanKind, isSynthetic(span), tagAndDuration))) {
      healthMetrics.onStatsInboxFull();
    }
    return error;
  }

  /** The old path's snapshot, built from the span on this thread; for tests. */
  @VisibleForTesting
  SpanSnapshot snapshotInline(CoreSpan<?> span) {
    PeerTagSchema schema =
        cachedPeerTagSchema != null ? cachedPeerTagSchema : bootstrapPeerTagSchema();
    SpanSnapshot snapshot = new SpanSnapshot();
    fill(span, span.isTopLevel(), schema, snapshot, null, null);
    return snapshot;
  }

  /** The entry {@link #publishEntry} would post, captured from the span; for tests. */
  @VisibleForTesting
  StatsEntry entryFor(CoreSpan<?> span) {
    PeerTagSchema schema =
        cachedPeerTagSchema != null ? cachedPeerTagSchema : bootstrapPeerTagSchema();
    String spanKind = span.getSpanKindString();
    if (spanKind == null) {
      spanKind = "";
    }
    boolean error = span.getError() > 0;
    long tagAndDuration =
        span.getDurationNano()
            | (error ? ERROR_TAG : 0L)
            | (span.isTopLevel() ? TOP_LEVEL_TAG : 0L);
    return new StatsEntry(
        span,
        layoutFor(peerTagSchemaFor(spanKind, schema)),
        spanKind,
        isSynthetic(span),
        tagAndDuration);
  }

  /** The layout for a peer schema: one each for none, the internal schema, and the current one. */
  private StatsEntry.Layout layoutFor(@Nullable PeerTagSchema schema) {
    StatsEntry.Layout[] layouts = this.layouts;
    for (StatsEntry.Layout layout : layouts) {
      if (layout.schema == schema) {
        return layout;
      }
    }
    StatsEntry.Layout layout =
        new StatsEntry.Layout(
            includeEndpointInMetrics,
            otlpStatsExportEnabled
                ? GRPC_STATUS_CODE_KEYS
                : new String[] {InstrumentationTags.GRPC_STATUS_CODE},
            schema,
            additionalTagsSchema,
            HTTP_METHOD,
            HTTP_ENDPOINT,
            HTTP_ROUTE);
    StatsEntry.Layout[] next = Arrays.copyOf(layouts, Math.min(layouts.length + 1, 4));
    if (layouts.length >= 4) {
      System.arraycopy(layouts, 1, next, 0, 3); // drop the oldest: a replaced peer schema
    }
    next[next.length - 1] = layout;
    this.layouts = next;
    return layout;
  }

  private volatile StatsEntry.Layout[] layouts = new StatsEntry.Layout[0];

  // TraceCapture.Capturer: called only on the aggregator thread.
  @Override
  public void expand(StatsEntry entry, SpanSnapshot into) {
    StatsEntry.Layout layout = entry.layout;
    String httpMethod = null;
    String httpEndpoint = null;
    if (includeEndpointInMetrics) {
      httpMethod = entry.getString(layout.method);
      httpEndpoint = entry.getString(layout.endpoint);
      // OTLP path falls back to http.route, as fill() does
      if (otlpStatsExportEnabled && httpEndpoint == null) {
        httpEndpoint = entry.getString(layout.route);
      }
    }
    CharSequence spanType = entry.spanType;
    String grpcStatusCode = null;
    if (otlpStatsExportEnabled) {
      for (int k = 0; k < layout.grpcCount && grpcStatusCode == null; k++) {
        grpcStatusCode = entry.getString(layout.grpcOffset + k);
      }
    } else if (spanType != null && RPC.contentEquals(spanType)) {
      grpcStatusCode = entry.getString(layout.grpcOffset);
    }
    PeerTagSchema schema = layout.schema;
    String[] peerTagValues = null;
    if (schema != null) {
      String[] buffer = this.peerTagValuesBuffer;
      if (buffer.length < schema.size()) {
        this.peerTagValuesBuffer = buffer = new String[schema.size()];
      }
      Arrays.fill(buffer, null);
      for (int i = 0; i < schema.size(); i++) {
        buffer[i] = entry.getString(layout.peerOffset + i);
      }
      peerTagValues = buffer; // an all-null buffer canonicalizes as a null array, as in capture()
    }
    String[] additional = this.additionalTagValuesBuffer;
    Arrays.fill(additional, null);
    for (int i = 0; i < layout.additionalCount; i++) {
      additional[i] = entry.getString(layout.additionalOffset + i);
    }
    into.set(
        entry.resourceName,
        entry.serviceName(),
        entry.operationName,
        entry.serviceNameSource(),
        spanType,
        entry.httpStatusCode,
        entry.synthetic,
        entry.traceRoot,
        entry.spanKind,
        schema,
        peerTagValues,
        httpMethod,
        httpEndpoint,
        grpcStatusCode,
        additional,
        entry.tagAndDuration);
  }

  /**
   * Captures a span's stats fields into {@code into}: on the producer for a posted snapshot, or on
   * the aggregator thread for its reused one. With buffers, tag values are read into them instead
   * of into arrays allocated on the first hit; a buffer with no values found canonicalizes the same
   * as a null array.
   */
  private void fill(
      CoreSpan<?> span,
      boolean isTopLevel,
      PeerTagSchema peerTagSchema,
      SpanSnapshot into,
      @Nullable String[] peerBuffer,
      @Nullable String[] additionalBuffer) {
    boolean error = span.getError() > 0;
    // Extract HTTP method and endpoint only if the feature is enabled
    String httpMethod = null;
    String httpEndpoint = null;
    if (includeEndpointInMetrics) {
      Object httpMethodObj = span.unsafeGetTag(HTTP_METHOD);
      httpMethod = httpMethodObj != null ? httpMethodObj.toString() : null;
      Object httpEndpointObj = span.unsafeGetTag(HTTP_ENDPOINT);
      // OTLP path falls back to http.route (mirrors libdatadog). The native v0.6 path keeps its
      // http.endpoint-only lookup so this doesn't change its aggregation key / wire output.
      if (otlpStatsExportEnabled && httpEndpointObj == null) {
        httpEndpointObj = span.unsafeGetTag(HTTP_ROUTE);
      }
      httpEndpoint = httpEndpointObj != null ? httpEndpointObj.toString() : null;
    }

    CharSequence spanType = span.getType();
    String grpcStatusCode = null;
    if (otlpStatsExportEnabled) {
      // OTLP path: probe every known gRPC status-code convention, no span-type gate, so a span
      // typed "grpc" (or carrying an OTel-style key) still surfaces rpc.response.status_code.
      grpcStatusCode = firstTag(span, GRPC_STATUS_CODE_KEYS);
    } else if (spanType != null && RPC.contentEquals(spanType)) {
      Object grpcStatusObj = span.unsafeGetTag(InstrumentationTags.GRPC_STATUS_CODE);
      grpcStatusCode = grpcStatusObj != null ? grpcStatusObj.toString() : null;
    }
    // DDSpan resolves this from a cached span.kind ordinal via a small lookup array, skipping a
    // tag-map lookup. Other CoreSpan impls fall back to the tag map by default.
    String spanKind = span.getSpanKindString();
    if (spanKind == null) {
      spanKind = "";
    }

    long tagAndDuration =
        span.getDurationNano() | (error ? ERROR_TAG : 0L) | (isTopLevel ? TOP_LEVEL_TAG : 0L);

    PeerTagSchema spanPeerTagSchema = peerTagSchemaFor(spanKind, peerTagSchema);
    String[] peerTagValues =
        spanPeerTagSchema == null
            ? null
            : captureTagValues(span, spanPeerTagSchema.lookup, peerBuffer);
    if (peerTagValues == null) {
      // capture returned no non-null values -- drop the schema reference so the consumer doesn't
      // bother iterating an all-null array.
      spanPeerTagSchema = null;
    }

    String[] additionalTagValues =
        captureTagValues(span, additionalTagsSchema.lookup, additionalBuffer);

    into.set(
        span.getResourceName(),
        span.getServiceName(),
        span.getOperationName(),
        span.getServiceNameSource(),
        spanType,
        span.getHttpStatusCode(),
        isSynthetic(span),
        span.getParentId() == 0,
        spanKind,
        spanPeerTagSchema,
        peerTagValues,
        httpMethod,
        httpEndpoint,
        grpcStatusCode,
        additionalTagValues,
        tagAndDuration);
  }

  /** Returns the first non-null span tag among {@code keys}, in order, or {@code null} if none. */
  private static String firstTag(CoreSpan<?> span, String[] keys) {
    for (String key : keys) {
      Object value = span.unsafeGetTag(key);
      if (value != null) {
        return value.toString();
      }
    }
    return null;
  }

  /**
   * One-time producer-side bootstrap of {@link #cachedPeerTagSchema}. Synchronized double-check
   * guards against two producers racing on the very first publish; after this returns, {@code
   * cachedPeerTagSchema} is non-null forever and the aggregator thread is the sole subsequent
   * mutator (see {@link #reconcilePeerTagSchema()}).
   */
  private synchronized PeerTagSchema bootstrapPeerTagSchema() {
    PeerTagSchema cached = cachedPeerTagSchema;
    if (cached != null) {
      return cached;
    }
    PeerTagSchema schema = buildPeerTagSchema();
    cachedPeerTagSchema = schema;
    return schema;
  }

  /**
   * Builds a fresh {@link PeerTagSchema} from the current state of feature discovery.
   *
   * <p>Read order matters: {@code DDAgentFeaturesDiscovery} exposes {@code peerTags()} and {@code
   * state()} as two separate accessors, each reading its volatile {@code discoveryState}
   * independently. If a discovery refresh interleaves between the two reads, we want to be left
   * with a schema whose embedded state is *stale* relative to its tag set rather than the other way
   * around -- that way the next reconcile sees a state mismatch and re-runs the deep compare to
   * pick up the change, instead of short-circuiting on a too-fresh state and missing it.
   *
   * <p>So read {@code state()} first, then {@code peerTags()}.
   */
  private PeerTagSchema buildPeerTagSchema() {
    String state = features.state();
    Set<String> names = features.peerTags();
    return PeerTagSchema.of(names == null ? Collections.<String>emptySet() : names, state);
  }

  /**
   * Single reset hook invoked on the aggregator thread at the end of each report cycle. Reconciles
   * the cached peer-tag schema against the latest feature discovery, then resets all cardinality
   * state together: the property handlers, both peer-tag schemas, and the additional tags schema.
   * New handlers added anywhere in this pipeline should be reset from here.
   */
  private void resetCardinalityHandlers() {
    reconcilePeerTagSchema();
    aggregator.resetCoreHandlers(healthMetrics, cardinalityLimitReporter);
    PeerTagSchema.INTERNAL.resetHandlers(healthMetrics, cardinalityLimitReporter);
    PeerTagSchema schema = cachedPeerTagSchema;
    if (schema != null) {
      schema.resetHandlers(healthMetrics, cardinalityLimitReporter);
    }
    additionalTagsSchema.resetHandlers(healthMetrics, cardinalityLimitReporter);
    cardinalityLimitReporter.reportIfDue();
  }

  /**
   * Reconciles {@link #cachedPeerTagSchema} with the latest feature discovery. Runs on the
   * aggregator thread once per reporting cycle via the reset hook passed to {@link Aggregator}.
   * Cheap fast path: an equality check against the cached schema's embedded {@link
   * DDAgentFeaturesDiscovery#state()} hash short-circuits when discovery's response hasn't changed
   * since the schema was built. On mismatch, a set compare distinguishes "discovery response
   * changed but peer tags are the same" (just update the cached state in place to preserve the warm
   * cardinality handlers) from "tags actually changed" (build a new schema and swap the volatile
   * reference).
   */
  private void reconcilePeerTagSchema() {
    // Report and discard the schema retired during the previous cycle. Snapshots queued after the
    // previous REPORT may still reference that schema and may have updated its blocked-value
    // counters during this cycle. Do this before the swap below, which may retire the current
    // schema
    // and keep it here until the next cycle.
    if (previousPeerTagSchema != null) {
      previousPeerTagSchema.resetHandlers(healthMetrics, cardinalityLimitReporter);
      previousPeerTagSchema = null;
    }
    PeerTagSchema cached = cachedPeerTagSchema;
    if (cached == null) {
      // First reset before the first publish -- producer-side bootstrap hasn't run yet.
      return;
    }
    String latestState = features.state();
    if (Objects.equals(cached.state, latestState)) {
      return;
    }
    Set<String> latestNames = features.peerTags();
    Set<String> normalized = latestNames == null ? Collections.emptySet() : latestNames;
    if (cached.hasSameTagsAs(normalized)) {
      cached.state = latestState;
    } else {
      // Tags actually changed: flush the outgoing schema's accumulated block telemetry before
      // discarding it, otherwise the partial-cycle blockedCounts would silently disappear. Flushing
      // into the reporter by tag name is also what carries block counts across the rebuild -- a
      // surviving tag's new handler resumes adding to the same reporter entry, so no per-tag
      // transfer or handler reuse is needed.
      cached.resetHandlers(healthMetrics, cardinalityLimitReporter);
      // Retain the outgoing schema for one more reset cycle so snapshots that captured it just
      // before this swap still have their post-swap block counts flushed (see the field doc).
      previousPeerTagSchema = cached;
      cachedPeerTagSchema = PeerTagSchema.of(normalized, latestState);
    }
  }

  /**
   * Picks the peer-tag schema for a span. The {@code peerTagSchema} argument is the per-trace
   * cached schema (read once in {@link #publish(List)} via the volatile {@link
   * #cachedPeerTagSchema}, with {@link #bootstrapPeerTagSchema()} taking care of the first-publish
   * window) -- always non-null but possibly empty when peer tags are unconfigured. For
   * internal-kind spans the static {@link PeerTagSchema#INTERNAL} schema is used regardless.
   */
  private static PeerTagSchema peerTagSchemaFor(String spanKind, PeerTagSchema peerTagSchema) {
    if (peerTagSchema.size() > 0 && PEER_AGGREGATION_KINDS.matches(spanKind)) {
      return peerTagSchema;
    }
    if (INTERNAL_KIND.matches(spanKind)) {
      return PeerTagSchema.INTERNAL;
    }
    return null;
  }

  /**
   * One bulk read per span over a schema's prebuilt lookup, instead of a lookup per name: the peer
   * tags, or the additional metric tags (raw values only -- length cap and canonicalization run on
   * the aggregator thread). Without a buffer, the values array is allocated only when a tag is
   * found, so a span holding none of them allocates nothing, and null means none are set. With a
   * buffer, it is cleared and filled, and returned whether or not anything was found.
   */
  private static String[] captureTagValues(
      CoreSpan<?> span, TagLookup lookup, @Nullable String[] buffer) {
    if (buffer == null) {
      return span.unsafeGetTagStrings(lookup);
    }
    Arrays.fill(buffer, null);
    return span.unsafeGetTagStrings(lookup, buffer);
  }

  private static boolean isSynthetic(CoreSpan<?> span) {
    CharSequence origin = span.getOrigin();
    return origin != null && SYNTHETICS_ORIGIN.contentEquals(origin);
  }

  public void stop() {
    if (null != cancellation) {
      cancellation.cancel();
    }
    inbox.offer(STOP);
  }

  @Override
  public void close() {
    stop();
    try {
      thread.join(THREAD_JOIN_TIMOUT_MS);
    } catch (InterruptedException ignored) {
    }
    // The OTLP stats writer owns a dedicated OTLP sender. Evict it now that the aggregator thread
    // has stopped, so no in-flight finishBucket() flush is still using the sender.
    if (metricWriter instanceof OtlpStatsMetricWriter) {
      ((OtlpStatsMetricWriter) metricWriter).shutdown();
    }
  }

  @Override
  public void onEvent(EventType eventType, String message) {
    healthMetrics.onClientStatPayloadSent();
    switch (eventType) {
      case DOWNGRADED:
        log.debug("Agent downgrade was detected");
        disable();
        healthMetrics.onClientStatDowngraded();
        break;
      case BAD_PAYLOAD:
        log.debug("bad metrics payload sent to trace agent: {}", message);
        healthMetrics.onClientStatErrorReceived();
        break;
      case ERROR:
        log.debug("trace agent errored receiving metrics payload: {}", message);
        healthMetrics.onClientStatErrorReceived();
        break;
      default:
        break;
    }
  }

  private void disable() {
    features.discover();
    if (!features.supportsMetrics()) {
      log.debug("Disabling metric reporting because an agent downgrade was detected");
      // Route the clear through the inbox so the aggregator thread is the only writer.
      // AggregateTable is not thread-safe; mutating it directly from this thread would race
      // with Drainer.accept on the aggregator thread.
      //
      // Best-effort single offer rather than the retry-loop pattern in report(). If the inbox is
      // full at downgrade time the clear is dropped, but the system self-heals: features.discover()
      // already flipped supportsMetrics() false, so producer publish() calls now skip the inbox;
      // the aggregator drains existing snapshots and ships them on the next report cycle; the
      // sink rejects that payload and fires DOWNGRADED again, which retries disable() against a
      // now-empty inbox. Worst case: one extra reporting cycle of stale data.
      inbox.offer(CLEAR);
    }
  }

  private static final class ReportTask implements AgentTaskScheduler.Task<ClientStatsAggregator> {

    @Override
    public void run(ClientStatsAggregator target) {
      target.report();
    }
  }

  @VisibleForTesting
  boolean isEmpty() {
    return inbox.isEmpty();
  }
}
