package com.datadog.debugger.probe;

import static com.datadog.debugger.probe.LogProbe.Capture.toLimits;
import static com.datadog.debugger.probe.LogProbe.CoordinatedSamplingState.Status.DROP;
import static com.datadog.debugger.probe.LogProbe.CoordinatedSamplingState.Status.EMIT;
import static datadog.trace.api.debugger.DebuggerMetricCollector.SkippedReason.BUDGET_EXCEEDED;
import static datadog.trace.api.debugger.DebuggerMetricCollector.SkippedReason.RATE_LIMIT;
import com.datadog.debugger.agent.DebuggerAgent;
import com.datadog.debugger.agent.Generated;
import com.datadog.debugger.agent.StringTemplateBuilder;
import com.datadog.debugger.el.EvaluationException;
import com.datadog.debugger.el.EvaluationTimeOutException;
import com.datadog.debugger.el.ProbeCondition;
import com.datadog.debugger.el.Value;
import com.datadog.debugger.el.ValueScript;
import com.datadog.debugger.instrumentation.DiagnosticMessage;
import com.datadog.debugger.instrumentation.InstrumentationResult;
import com.datadog.debugger.instrumentation.MethodInfo;
import com.datadog.debugger.instrumentation.MultiCapturedContextInstrumenter;
import com.datadog.debugger.instrumentation.SingleCapturedContextInstrumenter;
import com.datadog.debugger.sink.DebuggerSink;
import com.datadog.debugger.sink.Snapshot;
import com.datadog.debugger.util.ProbeBudget;
import com.datadog.debugger.util.WeakIdentityHashMap;
import com.squareup.moshi.Json;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonReader;
import com.squareup.moshi.JsonWriter;
import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.trace.api.Config;
import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.debugger.DebuggerMetricCollector;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.sampling.Sampler;
import datadog.trace.bootstrap.debugger.CapturedContext;
import datadog.trace.bootstrap.debugger.CapturedContextProbe;
import datadog.trace.bootstrap.debugger.EvaluationError;
import datadog.trace.bootstrap.debugger.Limits;
import datadog.trace.bootstrap.debugger.MethodLocation;
import datadog.trace.bootstrap.debugger.ProbeId;
import datadog.trace.bootstrap.debugger.ProbeImplementation;
import datadog.trace.bootstrap.debugger.ProbeRateLimiter;
import datadog.trace.bootstrap.debugger.util.TimeoutChecker;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.TracerAPI;
import datadog.trace.core.DDSpan;
import datadog.trace.core.DDSpanContext;
import datadog.trace.util.Strings;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores definition of a log probe
 */
public class LogProbe extends ProbeDefinition implements Sampled, CapturedContextProbe {
  private static final Logger LOGGER = LoggerFactory.getLogger(LogProbe.class);
  private static final Limits LIMITS = new Limits(1, 3, 8192, 5);
  private static final int LOG_MSG_LIMIT = 8192;
  private static final ContextKey<CoordinatedSamplingState> SAMPLING_KEY =
      ContextKey.named("debugger_sampling");
  public static final int CAPTURING_PROBE_BUDGET = 10;
  public static final int NON_CAPTURING_PROBE_BUDGET = 1000;

  /**
   * Stores part of a templated message either a str or an expression
   */
  public static class Segment {
    private final String str;
    private final ValueScript parsedExpr;

    public Segment(String str) {
      this.str = str;
      this.parsedExpr = null;
    }

    public Segment(ValueScript valueScript) {
      this.str = null;
      this.parsedExpr = valueScript;
    }

    public String getStr() {
      return str;
    }

    public String getExpr() {
      return parsedExpr != null ? parsedExpr.getDsl() : null;
    }

    public ValueScript getParsedExpr() {
      return parsedExpr;
    }

    @Generated
    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      Segment segment = (Segment) o;
      return Objects.equals(str, segment.str) && Objects.equals(parsedExpr, segment.parsedExpr);
    }

    @Generated
    @Override
    public int hashCode() {
      return Objects.hash(str, parsedExpr);
    }

    @Generated
    @Override
    public String toString() {
      return "Segment{" + "str='" + str + '\'' + ", parsedExr=" + parsedExpr + '}';
    }

    public static class SegmentJsonAdapter extends JsonAdapter<Segment> {
      private final ValueScript.ValueScriptAdapter valueScriptAdapter =
          new ValueScript.ValueScriptAdapter();

      @Override
      public Segment fromJson(JsonReader reader) throws IOException {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
          throw new IOException("Invalid Segment format, expect Json object");
        }
        JsonReader peekReader = reader.peekJson();
        peekReader.beginObject();
        Segment segment;
        String fieldName = peekReader.nextName();
        if ("str".equals(fieldName)) {
          reader.beginObject();
          // consume str
          reader.nextName();
          segment = new Segment(reader.nextString());
          reader.endObject();
        } else {
          segment = new Segment(valueScriptAdapter.fromJson(reader));
        }
        return segment;
      }

      @Override
      public void toJson(JsonWriter writer, Segment value) throws IOException {
        if (value == null) {
          writer.nullValue();
          return;
        }
        if (value.str != null) {
          writer.beginObject();
          writer.name("str");
          writer.value(value.str);
          writer.endObject();
        } else {
          valueScriptAdapter.toJson(writer, value.parsedExpr);
        }
      }
    }
  }

  /**
   * Stores capture limits
   */
  public static class Capture {
    private int maxReferenceDepth = Limits.DEFAULT_REFERENCE_DEPTH;
    private int maxCollectionSize = Limits.DEFAULT_COLLECTION_SIZE;
    private int maxLength = Limits.DEFAULT_LENGTH;
    private int maxFieldCount = Limits.DEFAULT_FIELD_COUNT;

    private Capture() {
      // for Moshi to assign default values
    }

    public Capture(int maxReferenceDepth, int maxCollectionSize, int maxLength, int maxFieldCount) {
      this.maxReferenceDepth = maxReferenceDepth;
      this.maxCollectionSize = maxCollectionSize;
      this.maxLength = maxLength;
      this.maxFieldCount = maxFieldCount;
    }

    public int getMaxReferenceDepth() {
      return maxReferenceDepth;
    }

    public int getMaxCollectionSize() {
      return maxCollectionSize;
    }

    public int getMaxLength() {
      return maxLength;
    }

    public int getMaxFieldCount() {
      return maxFieldCount;
    }

    @Generated
    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      Capture capture = (Capture) o;
      return maxReferenceDepth == capture.maxReferenceDepth
          && maxCollectionSize == capture.maxCollectionSize
          && maxLength == capture.maxLength
          && maxFieldCount == capture.maxFieldCount;
    }

    @Generated
    @Override
    public int hashCode() {
      return Objects.hash(maxReferenceDepth, maxCollectionSize, maxLength, maxFieldCount);
    }

    @Generated
    @Override
    public String toString() {
      return "Capture{"
          + "maxReferenceDepth="
          + maxReferenceDepth
          + ", maxCollectionSize="
          + maxCollectionSize
          + ", maxLength="
          + maxLength
          + ", maxFieldCount="
          + maxFieldCount
          + '}';
    }

    public static Limits toLimits(Capture capture) {
      if (capture == null) {
        return Limits.DEFAULT;
      }
      return new Limits(
          capture.maxReferenceDepth,
          capture.maxCollectionSize,
          capture.maxLength,
          capture.maxFieldCount
      );
    }
  }

  /**
   * Stores sampling configuration
   */
  public static class Sampling extends com.datadog.debugger.probe.Sampling {
    private double snapshotsPerSecond;

    public Sampling(double snapshotsPerSecond) {
      this.snapshotsPerSecond = snapshotsPerSecond;
    }

    public double getSnapshotsPerSecond() {
      return snapshotsPerSecond;
    }

    @Override
    public double getEventsPerSecond() {
      return snapshotsPerSecond;
    }

    @Generated
    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      Sampling sampling = (Sampling) o;
      return Double.compare(sampling.snapshotsPerSecond, snapshotsPerSecond) == 0;
    }

    @Generated
    @Override
    public int hashCode() {
      return Objects.hash(snapshotsPerSecond);
    }

    @Generated
    @Override
    public String toString() {
      return "Sampling{" + "snapshotsPerSecond=" + snapshotsPerSecond + '}';
    }
  }

  /**
   * Stores budget configuration: maximum number of events emitted over a time unit
   */
  public static class Budget {
    private final Long limit;
    private final String unit;

    public Budget(Long limit, String unit) {
      this.limit = limit;
      this.unit = unit;
    }

    public Long getLimit() {
      return limit;
    }

    public String getUnit() {
      return unit;
    }

    @Generated
    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      Budget that = (Budget) o;
      return Objects.equals(limit, that.limit) && Objects.equals(unit, that.unit);
    }

    @Generated
    @Override
    public int hashCode() {
      return Objects.hash(limit, unit);
    }

    @Generated
    @Override
    public String toString() {
      return "Budget{" + "limit=" + limit + ", unit=" + unit + '}';
    }
  }

  public static class CaptureExpression {
    private final String name;
    private final ValueScript expr;
    private final Capture capture;

    public CaptureExpression(String name, ValueScript expr, Capture capture) {
      this.name = name;
      this.expr = expr;
      this.capture = capture;
    }

    public String getName() {
      return name;
    }

    public ValueScript getExpr() {
      return expr;
    }

    public Capture getCapture() {
      return capture;
    }

    @Generated
    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      CaptureExpression that = (CaptureExpression) o;
      return Objects.equals(name, that.name)
          && Objects.equals(expr, that.expr)
          && Objects.equals(capture, that.capture);
    }

    @Generated
    @Override
    public int hashCode() {
      return Objects.hash(name, expr, capture);
    }

    @Generated
    @Override
    public String toString() {
      return "CaptureExpression{"
          + "name='"
          + name
          + '\''
          + ", expr="
          + expr
          + ", capture="
          + capture
          + '}';
    }
  }

  // Definition fields
  private final String template;
  private final List<Segment> segments;
  private final boolean captureSnapshot;
  private final List<CaptureExpression> captureExpressions;
  @Json(name = "when")
  private final ProbeCondition probeCondition;
  private final Capture capture;
  private final Sampling sampling;
  private final Budget budget;
  // processing state fields
  private transient Consumer<Snapshot> snapshotProcessor;
  protected transient Map<DDTraceId, AtomicInteger> traceBudgets =
      Collections.synchronizedMap(new WeakIdentityHashMap<>());
  protected transient ProbeBudget probeBudget;
  protected transient Sampler sampler;
  protected transient Sampler errorSampler;
  protected final transient Duration evalTimeout;

  // no-arg constructor is required by Moshi to avoid creating instance with unsafe and by-passing
  // constructors, including field initializers.
  public LogProbe() {
    this(
        LANGUAGE,
        null,
        Tag.fromStrings(null),
        null,
        MethodLocation.DEFAULT,
        null,
        null,
        false,
        null,
        null,
        null,
        null,
        null,
        Duration.ofMillis(Config.get().getDynamicInstrumentationEvalTimeout())
    );
  }

  public LogProbe(
      String language,
      ProbeId probeId,
      String[] tagStrs,
      Where where,
      MethodLocation evaluateAt,
      String template,
      List<Segment> segments,
      boolean captureSnapshot,
      ProbeCondition probeCondition,
      Capture capture,
      Sampling sampling,
      List<CaptureExpression> captureExpressions,
      Duration evalTimeout
  ) {
    this(
        language,
        probeId,
        Tag.fromStrings(tagStrs),
        where,
        evaluateAt,
        template,
        segments,
        captureSnapshot,
        probeCondition,
        capture,
        sampling,
        null,
        captureExpressions,
        evalTimeout
    );
  }

  private LogProbe(
      String language,
      ProbeId probeId,
      Tag[] tags,
      Where where,
      MethodLocation evaluateAt,
      String template,
      List<Segment> segments,
      boolean captureSnapshot,
      ProbeCondition probeCondition,
      Capture capture,
      Sampling sampling,
      Budget budget,
      List<CaptureExpression> captureExpressions,
      Duration evalTimeout
  ) {
    super(language, probeId, tags, where, evaluateAt);
    this.template = template;
    this.segments = segments;
    this.captureSnapshot = captureSnapshot;
    this.probeCondition = probeCondition;
    this.capture = capture;
    this.sampling = sampling;
    this.budget = budget;
    this.captureExpressions = captureExpressions;
    this.evalTimeout = evalTimeout;
  }

  public LogProbe(LogProbe.Builder builder) {
    this(
        builder.language,
        builder.probeId,
        Tag.fromStrings(builder.tagStrs),
        builder.where,
        builder.evaluateAt,
        builder.template,
        builder.segments,
        builder.captureSnapshot,
        builder.probeCondition,
        builder.capture,
        builder.sampling,
        builder.budget,
        builder.captureExpressions,
        builder.evalTimeout
    );
    this.snapshotProcessor = builder.snapshotProcessor;
    initSamplers();
  }

  public LogProbe copy() {
    return new LogProbe(
        language,
        new ProbeId(id, version),
        tags,
        where,
        evaluateAt,
        template,
        segments,
        captureSnapshot,
        probeCondition,
        capture,
        sampling,
        budget,
        captureExpressions,
        evalTimeout
    );
  }

  public String getTemplate() {
    return template;
  }

  public List<Segment> getSegments() {
    return segments;
  }

  public boolean isCaptureSnapshot() {
    return captureSnapshot;
  }

  public ProbeCondition getProbeCondition() {
    return probeCondition;
  }

  public Capture getCapture() {
    return capture;
  }

  public Sampling getSampling() {
    return sampling;
  }

  public Budget getBudget() {
    return budget;
  }

  /**
   * Initializes the runtime rate limiting state: samplers and event budget.
   *
   * @throws IllegalArgumentException if the budget definition is invalid; the probe must then be
   *     reported in error and not installed
   */
  public void initSamplers() {
    double rate = sampling != null
        ? sampling.getEventsPerSecond()
        : (isFullSnapshot()
        ? ProbeRateLimiter.DEFAULT_SNAPSHOT_RATE
        : ProbeRateLimiter.DEFAULT_LOG_RATE);
    sampler = ProbeRateLimiter.createSampler(rate);
    errorSampler = ProbeRateLimiter.createSampler(ProbeRateLimiter.DEFAULT_EVALUATION_ERROR_RATE);
    ProbeBudget.Listener listener = new BudgetStatusListener(getProbeId());
    probeBudget = budget == null
        ? ProbeBudget.defaultBudget(listener)
        : ProbeBudget.fromDefinition(budget.limit, budget.unit, listener);
  }

  public List<CaptureExpression> getCaptureExpressions() {
    return captureExpressions;
  }

  @Override
  public InstrumentationResult.Status instrument(
      MethodInfo methodInfo,
      List<DiagnosticMessage> diagnostics,
      List<Integer> probeIndices
  ) {
    // only capture entry values if explicitly not at Exit. By default, we are using evaluateAt=EXIT
    boolean captureEntry = getEvaluateAt() != MethodLocation.EXIT;
    if (probeIndices.size() == 1) {
      // special case for single probe
      return new SingleCapturedContextInstrumenter(
          this,
          methodInfo,
          diagnostics,
          probeIndices,
          isCaptureSnapshot(),
          captureEntry,
          toLimits(getCapture())
      )
        .instrument();
    }
    // fallbacks to multi probes handling
    return new MultiCapturedContextInstrumenter(
        this,
        methodInfo,
        diagnostics,
        probeIndices,
        isCaptureSnapshot(),
        captureEntry,
        toLimits(getCapture())
    )
      .instrument();
  }

  @Override
  public boolean isReadyToCapture() {
    if (probeBudget != null && !probeBudget.hasCapacity()) {
      // budget exhausted: skip condition evaluation, sampling and capture
      DebuggerAgent.getSink().skipSnapshot(id, BUDGET_EXCEEDED);
      return false;
    }
    if (!hasCondition()) {
      // we are sampling here to avoid creating CapturedContext when the sampling result is negative
      boolean sampled = trySample(sampler);
      if (!sampled) {
        DebuggerAgent.getSink().skipSnapshot(id, RATE_LIMIT);
      }
      return sampled;
    }
    return true;
  }

  @Override
  public void evaluate(
      CapturedContext context,
      CapturedContext.Status status,
      MethodLocation methodLocation,
      boolean singleProbe
  ) {
    if (!(status instanceof LogStatus)) {
      throw new IllegalStateException("Invalid status: " + status.getClass());
    }
    LogStatus logStatus = (LogStatus) status;
    if (!singleProbe && probeBudget != null && !probeBudget.hasCapacity()) {
      // several probes on the same method skip the per-probe isReadyToCapture check: skip
      // condition, template and capture expressions evaluation here once the budget is exhausted
      skipExhaustedBudget(logStatus, methodLocation);
      return;
    }
    if (!hasCondition()) {
      if (singleProbe) {
        // sampling was already done in isReadyToCapture so we assume that if we are executing the
        // current method it means the status should be sampled
        if (!logStatus.getDebugSessionStatus().isDisabled()) {
          logStatus.setSampled(true);
        }
      } else {
        // sample when no condition associated
        sample(logStatus, methodLocation);
      }
    }
    logStatus.setCondition(evaluateCondition(context, logStatus));
    CapturedContext.CapturedThrowable throwable = context.getCapturedThrowable();
    if (logStatus.hasConditionErrors() && throwable != null) {
      logStatus.addError(
          new EvaluationError(
              "uncaught exception",
              throwable.getType() + ": " + throwable.getMessage()
          )
      );
    }
    if (hasCondition() && (logStatus.getCondition() || logStatus.hasConditionErrors())) {
      // sample if probe has condition and condition is true or has error
      sample(logStatus, methodLocation);
    }
    processMsgTemplate(context, logStatus);
    processCaptureExpressions(context, logStatus);
  }

  private void skipExhaustedBudget(LogStatus logStatus, MethodLocation methodLocation) {
    logStatus.setSampled(false);
    logStatus.setCondition(false);
    // vetoes the commit of this hit even if capacity returns before the method exits, including
    // in an active debug session which otherwise sends regardless of sampling
    logStatus.setBudgetSkipped(true);
    // record the skip once per hit
    if (MethodLocation.isSame(methodLocation, evaluateAt)) {
      DebuggerAgent.getSink().skipSnapshot(id, BUDGET_EXCEEDED);
    }
  }

  private void processMsgTemplate(CapturedContext context, LogStatus logStatus) {
    if (!logStatus.isSampled() || !logStatus.getCondition()) {
      return;
    }
    StringTemplateBuilder logMessageBuilder =
        new StringTemplateBuilder(segments, LIMITS, evalTimeout);
    String msg = logMessageBuilder.evaluate(context, logStatus);
    if (msg != null && msg.length() > LOG_MSG_LIMIT) {
      StringBuilder sb = new StringBuilder(LOG_MSG_LIMIT + 3);
      sb.append(msg, 0, LOG_MSG_LIMIT);
      sb.append("...");
      msg = sb.toString();
    }
    logStatus.setMessage(msg);
  }

  private void sample(LogStatus logStatus, MethodLocation methodLocation) {
    if (logStatus.isForceSampling()) {
      return;
    }
    // sample only once and when we need to evaluate
    if (!MethodLocation.isSame(methodLocation, evaluateAt)) {
      return;
    }
    DebugSessionStatus debugSessionStatus = logStatus.getDebugSessionStatus();
    if (debugSessionStatus.isDisabled()) {
      return;
    }
    boolean sampled;
    if (debugSessionStatus.isActive()) {
      // LogStatus.shouldSend() emits unconditionally when the debug session is ACTIVE, so this
      // probe must not record a coordinated decision that shouldSend() would ignore anyway.
      // Instead, make sure the shared trace-level state lets the other full-snapshot probes on
      // this trace emit too, rather than leaving/recording a DROP that would suppress them.
      sampled = true;
      if (isFullSnapshot() && useCoordinatedSampling()) {
        forceCoordinatedEmit();
      }
    } else if (logStatus.hasConditionErrors()) {
      // error snapshots carry no captures:
      // use a dedicated sampler, outside of coordinated and global sampling
      sampled = errorSampler.sample();
    } else {
      sampled = trySample(sampler);
    }
    logStatus.setSampled(sampled);
    if (!sampled) {
      DebuggerAgent.getSink().skipSnapshot(id, RATE_LIMIT);
    }
  }

  private boolean evaluateCondition(CapturedContext capture, LogStatus status) {
    if (probeCondition == null) {
      return true;
    }
    try {
      Duration timeout = Duration.ofMillis(Config.get().getDynamicInstrumentationEvalTimeout());
      TimeoutChecker timeoutChecker = TimeoutChecker.create(Config.get(), timeout);
      if (!probeCondition.execute(capture, timeoutChecker)) {
        return false;
      }
    } catch (EvaluationTimeOutException ex) {
      DebuggerAgent
        .getSink()
        .skipSnapshot(id, DebuggerMetricCollector.SkippedReason.EVALUATION_TIME_OUT);
      status.addError(new EvaluationError(ex.getExpr(), ex.getMessage()));
      status.setConditionErrors(true);
      return false;
    } catch (EvaluationException ex) {
      status.addError(new EvaluationError(ex.getExpr(), ex.getMessage()));
      status.setConditionErrors(true);
      return false;
    } catch (Exception ex) {
      // catch all for unexpected exceptions
      status.addError(new EvaluationError(probeCondition.getDslExpression(), ex.getMessage()));
      status.setConditionErrors(true);
      return false;
    }
    return true;
  }

  @Override
  public void commit(
      CapturedContext entryContext,
      CapturedContext exitContext,
      List<CapturedContext.CapturedThrowable> caughtExceptions
  ) {
    Snapshot snapshot = createSnapshot();
    boolean shouldCommit = fillSnapshot(entryContext, exitContext, caughtExceptions, snapshot);
    DebuggerSink sink = DebuggerAgent.getSink();
    if (shouldCommit) {
      if (acquireBudgets(sink)) {
        commitSnapshot(snapshot, sink);
        if (snapshotProcessor != null) {
          snapshotProcessor.accept(snapshot);
        }
      }
    }
  }

  /**
   * Holds the once-per-trace coordinated sampling decision shared by all full-snapshot probes on a
   * given local root span, so that either all of them emit or none of them do.
   */
  static class CoordinatedSamplingState {
    /**
     * Outcome of the first probe's sampling decision for the trace, cached on the root span.
     */
    enum Status {
      /**
       * The trace was not sampled; every probe sharing this state must not emit.
       */
      DROP,
      /**
       * The trace was sampled; probes sharing this state may emit, once each.
       */
      EMIT
    }

    private final Set<String> emittedProbeIds;
    private final Status status;

    CoordinatedSamplingState(Status status) {
      this.status = status;
      if (status == EMIT) {
        emittedProbeIds = ConcurrentHashMap.newKeySet();
      } else {
        emittedProbeIds = Collections.emptySet();
      }
    }

    boolean tryEmit(String probeEncodedId) {
      return status == EMIT && emittedProbeIds.add(probeEncodedId);
    }
  }

  /**
   * Whether this probe shares the trace-wide {@link CoordinatedSamplingState} with other
   * full-snapshot probes on the same local root span, so they all emit together or not at all.
   * Probes with their own independent sampling flow (e.g. {@link ExceptionProbe}) must not
   * participate, or their unrelated decision would leak into (and be leaked into by) ordinary
   * snapshot probes sharing the same trace.
   */
  protected boolean useCoordinatedSampling() {
    return true;
  }

  private boolean trySample(Sampler sampler) {
    if (!isFullSnapshot()) {
      return ProbeRateLimiter.tryProbe(sampler, false);
    }
    if (!useCoordinatedSampling()) {
      return ProbeRateLimiter.tryProbe(sampler, true);
    }

    AgentSpan localRootSpan = getActiveLocalRootSpan();
    if (localRootSpan == null) {
      return ProbeRateLimiter.tryProbe(sampler, true);
    }

    CoordinatedSamplingState state = Context.from(localRootSpan).get(SAMPLING_KEY);
    if (state == null) {
      synchronized (localRootSpan) {
        Context traceContext = Context.from(localRootSpan);
        state = traceContext.get(SAMPLING_KEY);
        if (state == null) {
          boolean sampled = ProbeRateLimiter.tryProbe(sampler, true);
          state = new CoordinatedSamplingState(sampled ? EMIT : DROP);
          traceContext.with(SAMPLING_KEY, state).attachTo(localRootSpan);
        }
      }
    }
    return state.tryEmit(getProbeId().getEncodedId());
  }

  /**
   * Ensures the trace-level coordinated sampling state allows emission, upgrading a previously
   * cached DROP (recorded by an ordinary probe before this debug session became active) so that
   * every full-snapshot probe on this trace gets a chance to emit.
   */
  private void forceCoordinatedEmit() {
    AgentSpan localRootSpan = getActiveLocalRootSpan();
    if (localRootSpan == null) {
      return;
    }
    synchronized (localRootSpan) {
      Context traceContext = Context.from(localRootSpan);
      CoordinatedSamplingState state = traceContext.get(SAMPLING_KEY);
      if (state == null || state.status != EMIT) {
        traceContext.with(SAMPLING_KEY, new CoordinatedSamplingState(EMIT)).attachTo(localRootSpan);
      }
    }
  }

  private AgentSpan getActiveLocalRootSpan() {
    TracerAPI tracer = AgentTracer.get();
    AgentSpan activeSpan = tracer != null ? tracer.activeSpan() : null;
    if (activeSpan == null || activeSpan == AgentTracer.noopSpan()) {
      return null;
    }
    AgentSpan localRootSpan = activeSpan.getLocalRootSpan();
    return localRootSpan != AgentTracer.noopSpan() ? localRootSpan : null;
  }

  protected Snapshot createSnapshot() {
    int maxDepth = capture != null ? capture.maxReferenceDepth : -1;
    return new Snapshot(Thread.currentThread(), this, maxDepth);
  }

  protected boolean fillSnapshot(
      CapturedContext entryContext,
      CapturedContext exitContext,
      List<CapturedContext.CapturedThrowable> caughtExceptions,
      Snapshot snapshot
  ) {
    String probeEncodedId = getProbeId().getEncodedId();
    LogStatus entryStatus = convertStatus(entryContext.getStatus(probeEncodedId));
    LogStatus exitStatus = convertStatus(exitContext.getStatus(probeEncodedId));
    String message = null;
    switch (evaluateAt) {
      case ENTRY:
      case DEFAULT:
        message = entryStatus.getMessage();
        break;
      case EXIT:
        message = exitStatus.getMessage();
        break;
    }
    boolean shouldCommit = false;
    if (entryStatus.shouldSend() && exitStatus.shouldSend()) {
      snapshot.setTraceId(CorrelationIdentifier.getTraceId());
      snapshot.setSpanId(CorrelationIdentifier.getSpanId());
      if (isFullSnapshot()) {
        assignCaptures(snapshot, entryContext, exitContext);
      }
      snapshot.setMessage(message);
      snapshot.setDuration(exitContext.getDuration());
      snapshot.addCaughtExceptions(caughtExceptions);
      shouldCommit = true;
    }
    if (entryStatus.shouldReportError()) {
      populateErrors(entryContext, snapshot, entryStatus, snapshot::setEntry);
      shouldCommit = true;
    }
    if (exitStatus.shouldReportError()) {
      populateErrors(exitContext, snapshot, exitStatus, snapshot::setExit);
      shouldCommit = true;
    }
    return shouldCommit;
  }

  private void assignCaptures(
      Snapshot snapshot,
      CapturedContext entryContext,
      CapturedContext exitContext
  ) {
    if (isCaptureSnapshot()) {
      addContextWithoutCaptureExpressions(entryContext, snapshot::setEntry);
      addContextWithoutCaptureExpressions(exitContext, snapshot::setExit);
    } else if (captureExpressions != null) {
      addFilteredCaptureExpressions(entryContext, snapshot::setEntry);
      addFilteredCaptureExpressions(exitContext, snapshot::setExit);
    }
  }

  private void addContextWithoutCaptureExpressions(
      CapturedContext context,
      Consumer<CapturedContext> setContext
  ) {
    // no capture expressions, assign directly the context in the snapshot
    if (context.getCaptureExpressions() == null || context.getCaptureExpressions().isEmpty()) {
      setContext.accept(context);
      return;
    }
    CapturedContext newContext = context.copyWithoutCaptureExpressions();
    setContext.accept(newContext);
  }

  private void addFilteredCaptureExpressions(
      CapturedContext capturedContext,
      Consumer<CapturedContext> setContext
  ) {
    Map<String, CapturedContext.CapturedValue> contextCapExpr =
        capturedContext.getCaptureExpressions();
    if (contextCapExpr != null && !contextCapExpr.isEmpty()) {
      CapturedContext newContext = new CapturedContext();
      for (CaptureExpression capExprDef : captureExpressions) {
        CapturedContext.CapturedValue capturedValue = contextCapExpr.get(capExprDef.getName());
        if (capturedValue != null) {
          newContext.addCaptureExpression(capturedValue);
        } else {
          LOGGER.debug("{} capture expression not found in CapturedContext", capExprDef.getName());
        }
      }
      setContext.accept(newContext);
    }
  }

  private void processCaptureExpressions(CapturedContext context, LogStatus logStatus) {
    if (captureExpressions == null || !logStatus.shouldSend()) {
      return;
    }
    for (CaptureExpression captureExpression : captureExpressions) {
      try {
        Duration timeout = Duration.ofMillis(Config.get().getDynamicInstrumentationEvalTimeout());
        TimeoutChecker timeoutChecker = TimeoutChecker.create(Config.get(), timeout);
        Value<?> result = captureExpression.expr.execute(context, timeoutChecker);
        if (result.isUndefined()) {
          throw new EvaluationException("UNDEFINED", captureExpression.getExpr().getDsl());
        }
        if (result.isNull()) {
          context.addCaptureExpression(CapturedContext.CapturedValue.of(
              captureExpression.getName(),
              Object.class.getTypeName(),
              null
          ));
        } else {
          if (captureExpression.capture != null) {
            context.addCaptureExpression(Value.toCapturedSnapshot(
                captureExpression.getName(),
                result,
                captureExpression.capture.maxReferenceDepth,
                captureExpression.capture.maxCollectionSize,
                captureExpression.capture.maxLength,
                captureExpression.capture.maxFieldCount
            ));
          } else {
            // inherit from probe capture field because no specific capture
            if (capture != null) {
              context.addCaptureExpression(Value.toCapturedSnapshot(
                  captureExpression.getName(),
                  result,
                  capture.maxReferenceDepth,
                  capture.maxCollectionSize,
                  capture.maxLength,
                  capture.maxFieldCount
              ));
            } else {
              context.addCaptureExpression(Value.toCapturedSnapshot(
                  captureExpression.getName(),
                  result
              ));
            }
          }
        }
      } catch (EvaluationException ex) {
        logStatus.addError(new EvaluationError(ex.getExpr(), ex.getMessage()));
        logStatus.setLogTemplateErrors(true);
      } catch (Exception ex) {
        // catch all for unexpected exceptions
        logStatus.addError(
            new EvaluationError(captureExpression.getExpr().getDsl(), ex.getMessage())
        );
        logStatus.setLogTemplateErrors(true);
      }
    }
  }

  private static void populateErrors(
      CapturedContext context,
      Snapshot snapshot,
      LogStatus status,
      Consumer<CapturedContext> contextSetter
  ) {
    if (context.getCapturedThrowable() != null) {
      // report also uncaught exception
      contextSetter.accept(context);
    }
    snapshot.addEvaluationErrors(status.getErrors());
    if (status.getMessage() != null) {
      snapshot.setMessage(status.getMessage());
    } else if (!status.getErrors().isEmpty()) {
      snapshot.setMessage(status.getErrors().get(0).getMessage());
    }
  }

  private LogStatus convertStatus(CapturedContext.Status status) {
    if (status == CapturedContext.Status.EMPTY_STATUS) {
      return LogStatus.EMPTY_LOG_STATUS;
    }
    if (status == CapturedContext.Status.EMPTY_CAPTURING_STATUS) {
      return LogStatus.EMPTY_CAPTURING_LOG_STATUS;
    }
    return (LogStatus) status;
  }

  protected void commitSnapshot(Snapshot snapshot, DebuggerSink sink) {
    /*
     * Record stack trace having the caller of this method as 'top' frame.
     * For this it is necessary to discard:
     * - Thread.currentThread().getStackTrace()
     * - Snapshot.recordStackTrace()
     * - LogProbe.commitSnapshot
     * - ProbeDefinition.commit()
     * - DebuggerContext.commit() or DebuggerContext.evalAndCommit()
     */
    if (isFullSnapshot()) {
      snapshot.recordStackTrace(5);
      sink.addSnapshot(snapshot);
    } else {
      sink.addHighRateSnapshot(snapshot);
    }
  }

  @Override
  public void commit(CapturedContext lineContext, int line) {
    LogStatus status = (LogStatus) lineContext.getStatus(getProbeId().getEncodedId());
    if (status == null) {
      return;
    }
    DebuggerSink sink = DebuggerAgent.getSink();
    Snapshot snapshot = createSnapshot();
    boolean shouldCommit = false;
    if (status.shouldSend()) {
      if (isFullSnapshot()) {
        // freeze context just before commit because line probes have only one context
        Duration timeout = Duration.ofMillis(Config
          .get()
          .getDynamicInstrumentationCaptureTimeout());
        lineContext.freeze(TimeoutChecker.create(Config.get(), timeout));
        snapshot.addLine(lineContext, line);
      }
      snapshot.setTraceId(CorrelationIdentifier.getTraceId());
      snapshot.setSpanId(CorrelationIdentifier.getSpanId());
      snapshot.setMessage(status.getMessage());
      shouldCommit = true;
    }
    if (status.shouldReportError()) {
      snapshot.addEvaluationErrors(status.getErrors());
      shouldCommit = true;
    }
    if (shouldCommit && acquireBudgets(sink)) {
      commitSnapshot(snapshot, sink);
    }
  }

  @Override
  public boolean hasCondition() {
    return probeCondition != null;
  }

  protected String getDebugSessionId() {
    return getTagMap().get("session_id");
  }

  @Override
  public CapturedContext.Status createStatus() {
    return new LogStatus(this);
  }

  public static class LogStatus extends CapturedContext.Status {
    public static final LogStatus EMPTY_LOG_STATUS =
        new LogStatus(ProbeImplementation.UNKNOWN, false);
    public static final LogStatus EMPTY_CAPTURING_LOG_STATUS =
        new LogStatus(ProbeImplementation.UNKNOWN, true);
    private boolean condition = true;
    private final DebugSessionStatus debugSessionStatus;
    private boolean hasLogTemplateErrors;
    private boolean hasConditionErrors;
    private boolean sampled = true;
    private boolean forceSampling;
    private boolean budgetSkipped;
    private String message;

    public LogStatus(ProbeImplementation probeImplementation) {
      super(probeImplementation);
      debugSessionStatus = debugSessionStatus();
    }

    private LogStatus(ProbeImplementation probeImplementation, boolean condition) {
      this(probeImplementation);
      this.condition = condition;
    }

    @Override
    public boolean shouldFreezeContext() {
      return sampled && (((LogProbe) probeImplementation).isFullSnapshot()) && shouldSend();
    }

    @Override
    public boolean isCapturing() {
      return condition;
    }

    public boolean shouldSend() {
      if (budgetSkipped) {
        // evaluation was skipped because the probe budget was exhausted
        return false;
      }
      DebugSessionStatus status = getDebugSessionStatus();
      // an ACTIVE status overrides the sampling as the sampling decision was made by the trigger
      // probe
      return status.isActive()
          || !status.isDefined() && sampled && condition && !hasConditionErrors;
    }

    public boolean shouldReportError() {
      return !budgetSkipped && sampled && (hasConditionErrors || hasLogTemplateErrors);
    }

    public boolean getCondition() {
      return condition;
    }

    public DebugSessionStatus getDebugSessionStatus() {
      return debugSessionStatus;
    }

    private DebugSessionStatus debugSessionStatus() {
      if (probeImplementation instanceof LogProbe) {
        LogProbe definition = (LogProbe) probeImplementation;
        Map<String, String> sessions = getDebugSessions();
        String sessionId = definition.getDebugSessionId();
        if (sessionId == null) {
          return DebugSessionStatus.NONE;
        }
        return "1".equals(sessions.get(sessionId)) || "1".equals(sessions.get("*"))
            ? DebugSessionStatus.ACTIVE
            : DebugSessionStatus.DISABLED;
      }

      return DebugSessionStatus.NONE;
    }

    public void setCondition(boolean value) {
      this.condition = value;
    }

    public boolean hasConditionErrors() {
      return hasConditionErrors;
    }

    public void setConditionErrors(boolean value) {
      this.hasConditionErrors = value;
    }

    public boolean hasLogTemplateErrors() {
      return hasLogTemplateErrors;
    }

    public void setLogTemplateErrors(boolean value) {
      this.hasLogTemplateErrors = value;
    }

    public void setMessage(String message) {
      this.message = message;
    }

    public String getMessage() {
      return message;
    }

    public void setSampled(boolean sampled) {
      this.sampled = sampled;
    }

    public boolean isSampled() {
      return sampled;
    }

    public boolean isBudgetSkipped() {
      return budgetSkipped;
    }

    public void setBudgetSkipped(boolean budgetSkipped) {
      this.budgetSkipped = budgetSkipped;
    }

    public boolean isForceSampling() {
      return forceSampling;
    }

    public void setForceSampling(boolean forceSampling) {
      this.forceSampling = forceSampling;
    }

    @Override
    public String toString() {
      return "LogStatus{"
          + ", probeId="
          + probeImplementation.getId()
          + ", condition="
          + condition
          + ", debugSessionStatus="
          + debugSessionStatus
          + ", forceSampling="
          + forceSampling
          + ", hasConditionErrors="
          + hasConditionErrors
          + ", hasLogTemplateErrors="
          + hasLogTemplateErrors
          + ", message='"
          + message
          + '\''
          + ", sampled="
          + sampled
          + '}';
    }
  }

  /**
   * Consumes one unit of the probe budget. Last gate before sending: condition and sampling have
   * already been passed.
   */
  private boolean tryAcquireBudget(DebuggerSink sink) {
    if (probeBudget == null || probeBudget.tryAcquire()) {
      return true;
    }
    sink.skipSnapshot(id, BUDGET_EXCEEDED);
    return false;
  }

  /**
   * Reports probe budget transitions as probe statuses.
   */
  @VisibleForTesting
  static class BudgetStatusListener implements ProbeBudget.Listener {
    private final ProbeId probeId;

    BudgetStatusListener(ProbeId probeId) {
      this.probeId = probeId;
    }

    @Override
    public void onBudgetExceeded(ProbeBudget budget) {
      DebuggerSink sink = DebuggerAgent.getSink();
      if (sink != null) {
        sink.getProbeStatusSink().addBudgetExceeded(probeId, budget);
      }
    }

    @Override
    public void onEmitting(ProbeBudget budget) {
      DebuggerSink sink = DebuggerAgent.getSink();
      if (sink != null) {
        sink.getProbeStatusSink().addBudgetEmitting(probeId);
      }
    }
  }

  /**
   * Applies the per-trace budget (debug sessions only), then the probe budget. A hit over the trace
   * budget is still counted in the root span tag but does not consume the probe budget; a hit
   * dropped by the probe budget is not counted in the trace.
   */
  private boolean acquireBudgets(DebuggerSink sink) {
    AtomicInteger traceBudgetLevel = getTraceBudgetLevel();
    if (traceBudgetLevel == null) {
      return tryAcquireBudget(sink);
    }
    int level = traceBudgetLevel.incrementAndGet();
    boolean inTraceBudget =
        level <= (captureSnapshot ? CAPTURING_PROBE_BUDGET : NON_CAPTURING_PROBE_BUDGET);
    if (inTraceBudget && !tryAcquireBudget(sink)) {
      traceBudgetLevel.decrementAndGet();
      return false;
    }
    TracerAPI tracer = AgentTracer.get();
    AgentSpan span = tracer != null ? tracer.activeSpan() : null;
    if (span != null) {
      span.getLocalRootSpan().setTag(
          Strings.format("_dd.ld.probe_id.%s", id),
          traceBudgetLevel.get()
      );
    }
    return inTraceBudget;
  }

  private AtomicInteger getTraceBudgetLevel() {
    TracerAPI tracer = AgentTracer.get();
    AgentSpan span = tracer != null ? tracer.activeSpan() : null;
    return getDebugSessionId() == null || span == null
        ? null
        : traceBudgets.computeIfAbsent(span.getLocalRootSpan().getTraceId(), id -> new AtomicInteger());
  }

  private boolean isFullSnapshot() {
    return isCaptureSnapshot() || captureExpressions != null;
  }

  @Generated
  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    LogProbe that = (LogProbe) o;
    return Objects.equals(language, that.language)
        && Objects.equals(id, that.id)
        && version == that.version
        && Arrays.equals(tags, that.tags)
        && Objects.equals(tagMap, that.tagMap)
        && Objects.equals(where, that.where)
        && Objects.equals(evaluateAt, that.evaluateAt)
        && Objects.equals(template, that.template)
        && Objects.equals(segments, that.segments)
        && Objects.equals(captureSnapshot, that.captureSnapshot)
        && Objects.equals(captureExpressions, that.captureExpressions)
        && Objects.equals(probeCondition, that.probeCondition)
        && Objects.equals(capture, that.capture)
        && Objects.equals(sampling, that.sampling)
        && Objects.equals(budget, that.budget);
  }

  @Generated
  @Override
  public int hashCode() {
    int result = Objects.hash(
        language,
        id,
        version,
        tagMap,
        where,
        evaluateAt,
        template,
        segments,
        captureSnapshot,
        captureExpressions,
        probeCondition,
        capture,
        sampling,
        budget
    );
    result = 31 * result + Arrays.hashCode(tags);
    return result;
  }

  @Generated
  @Override
  public String toString() {
    return getClass().getSimpleName()
        + "{"
        + "id='"
        + id
        + '\''
        + ", version="
        + version
        + ", tags="
        + Arrays.toString(tags)
        + ", where="
        + where
        + ", evaluateAt="
        + evaluateAt
        + ", template='"
        + template
        + '\''
        + ", segments="
        + segments
        + ", captureSnapshot="
        + captureSnapshot
        + ", when="
        + probeCondition
        + ", capture="
        + capture
        + ", sampling="
        + sampling
        + ", budget="
        + budget
        + ", captureExpressions="
        + captureExpressions
        + "} ";
  }

  public static LogProbe.Builder builder() {
    return new Builder();
  }

  public static class Builder extends ProbeDefinition.Builder<Builder> {
    private String template;
    private List<Segment> segments;
    private boolean captureSnapshot;
    private ProbeCondition probeCondition;
    private Capture capture;
    private Sampling sampling;
    private Budget budget;
    private List<CaptureExpression> captureExpressions;
    private Consumer<Snapshot> snapshotProcessor;
    private Duration evalTimeout =
        Duration.ofMillis(Config.get().getDynamicInstrumentationEvalTimeout());

    public Builder snapshotProcessor(Consumer<Snapshot> processor) {
      this.snapshotProcessor = processor;
      return this;
    }

    public Builder template(String template, List<Segment> segments) {
      this.template = template;
      this.segments = segments;
      return this;
    }

    public Builder captureSnapshot(boolean captureSnapshot) {
      this.captureSnapshot = captureSnapshot;
      return this;
    }

    public Builder capture(Capture capture) {
      this.capture = capture;
      return this;
    }

    public Builder sampling(Sampling sampling) {
      this.sampling = sampling;
      return this;
    }

    public Builder budget(Budget budget) {
      this.budget = budget;
      return this;
    }

    public Builder budget(long limit, String unit) {
      return budget(new Budget(limit, unit));
    }

    public Builder when(ProbeCondition probeCondition) {
      this.probeCondition = probeCondition;
      return this;
    }

    public Builder capture(
        int maxReferenceDepth,
        int maxCollectionSize,
        int maxLength,
        int maxFieldCount
    ) {
      return capture(new Capture(maxReferenceDepth, maxCollectionSize, maxLength, maxFieldCount));
    }

    public Builder sampling(double rateLimit) {
      return sampling(new Sampling(rateLimit));
    }

    public Builder captureExpressions(List<CaptureExpression> captureExpressions) {
      this.captureExpressions = captureExpressions;
      return this;
    }

    public Builder evalTimeout(Duration evalTimeout) {
      this.evalTimeout = evalTimeout;
      return this;
    }

    public LogProbe build() {
      return new LogProbe(this);
    }
  }

  @SuppressForbidden // String#split(String)
  private static Map<String, String> getDebugSessions() {
    HashMap<String, String> sessions = new HashMap<>();
    TracerAPI tracer = AgentTracer.get();
    if (tracer != null) {
      AgentSpan span = tracer.activeSpan();
      if (span instanceof DDSpan) {
        DDSpanContext spanContext = (DDSpanContext) span.spanContext();
        String debug = spanContext.getPropagationTags().getDebugPropagation();
        if (debug != null) {
          String[] entries = debug.split(",");
          for (String entry : entries) {
            if (!entry.contains(":")) {
              sessions.put("*", entry);
            } else {
              String[] values = entry.split(":");
              sessions.put(values[0], values[1]);
            }
          }
        }
      }
    }
    return sessions;
  }
}
