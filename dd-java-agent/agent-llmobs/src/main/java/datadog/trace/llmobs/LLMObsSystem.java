package datadog.trace.llmobs;

import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.trace.api.Config;
import datadog.trace.api.WellKnownTags;
import datadog.trace.api.llmobs.LLMObs;
import datadog.trace.api.llmobs.LLMObsConfig;
import datadog.trace.api.llmobs.LLMObsInternal;
import datadog.trace.api.llmobs.LLMObsSampler;
import datadog.trace.api.llmobs.LLMObsSpan;
import datadog.trace.api.llmobs.LLMObsTags;
import datadog.trace.api.telemetry.LLMObsMetricCollector;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.llmobs.domain.DDLLMObsSpan;
import datadog.trace.llmobs.domain.LLMObsEval;
import datadog.trace.llmobs.domain.LLMObsFeedbackEvent;
import datadog.trace.util.AgentThreadFactory.AgentThread;
import java.lang.instrument.Instrumentation;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LLMObsSystem {

  private static final Logger LOGGER = LoggerFactory.getLogger(LLMObsSystem.class);

  private static final String CUSTOM_MODEL_VAL = "custom";

  private static final String EVAL_METRIC_API_PATH = "api/intake/llm-obs/v1/eval-metric";
  // Feedback is a v2 concept: submitter, the feedback-only targets and the non-score value types
  // only exist there. Evaluations deliberately stay on v1 with their existing flat payload; both
  // now carry event_kind, so the two are told apart the same way as in dd-trace-py and dd-trace-js.
  private static final String FEEDBACK_API_PATH = "api/intake/llm-obs/v2/eval-metric";

  private static final int QUEUE_CAPACITY = 1024;
  private static final long FLUSH_INTERVAL_MS = 100;

  /**
   * Starts LLM Observability.
   *
   * @param inst the instrumentation of the agent
   * @param sco the shared communication objects
   * @param llmObs the LLM Observability settings
   */
  public static void start(
      Instrumentation inst, SharedCommunicationObjects sco, LLMObsConfig llmObs) {
    if (!llmObs.enabled()) {
      LOGGER.debug("LLM Observability is disabled");
      return;
    }

    // TODO(CFG-17) Receive the service identity settings as a config group.
    Config config = Config.get();

    // LLMObs spans need a real tracer (buildSpan() returns null on the no-op one), so keep the
    // no-op SDK when none is installed. Mirrors TracerInstaller.installGlobalTracer, which still
    // installs one for CI Visibility.
    if (!config.isTraceEnabled() && !config.isCiVisibilityEnabled()) {
      LOGGER.debug("LLM Observability is disabled: no tracer is installed (dd.trace.enabled)");
      return;
    }

    sco.createRemaining(config);

    String mlApp = llmObs.mlApp(config.getServiceName());
    WellKnownTags wellKnownTags = config.getWellKnownTags();
    // DDLLMObsSpan applies the default ml_app last, after in-process and propagated values have had
    // their chance.
    LLMObsInternal.setSpanFactory(
        new LLMObsManualSpanFactory(wellKnownTags, mlApp, LLMObsSampler.fromConfig(llmObs)));

    LLMObsInternal.setEvalProcessor(new LLMObsCustomEvalProcessor(mlApp, sco, config, llmObs));

    LLMObsInternal.setFeedbackProcessor(
        new LLMObsCustomFeedbackProcessor(mlApp, sco, config, llmObs));

    // Not a Propagator: nothing is written to the carrier here. The tracing codecs ask for these
    // values while serializing x-datadog-tags / tracestate, so they are resolved per injection and
    // never held on the span context, which every span in the trace shares.
    LLMObsInternal.setPropagationSource(new LLMObsContextPropagationSource());
  }

  private static class LLMObsCustomFeedbackProcessor implements LLMObs.LLMObsFeedbackProcessor {
    private final String defaultMLApp;
    private final LLMObsIntakeWorker<LLMObsFeedbackEvent> feedbackProcessingWorker;

    public LLMObsCustomFeedbackProcessor(
        String defaultMLApp, SharedCommunicationObjects sco, Config config, LLMObsConfig llmObs) {

      this.defaultMLApp = defaultMLApp;
      this.feedbackProcessingWorker =
          new LLMObsIntakeWorker<>(
              "feedback",
              FEEDBACK_API_PATH,
              AgentThread.LLMOBS_FEEDBACK_PROCESSOR,
              QUEUE_CAPACITY,
              FLUSH_INTERVAL_MS,
              TimeUnit.MILLISECONDS,
              sco,
              config,
              llmObs,
              LLMObsFeedbackEvent.batchSerializer());
      this.feedbackProcessingWorker.start();
    }

    @Override
    public void submitFeedback(LLMObs.Feedback feedback) {
      if (feedback == null) {
        LLMObsMetricCollector.get().recordFeedbackSubmitted(null, null, "invalid_feedback");
        LOGGER.error("null feedback provided, feedback not recorded");
        return;
      }

      // The builder never throws so that instrumented code stays safe when the agent is absent;
      // validation happens here instead, only once LLM Observability is actually enabled.
      LLMObs.Feedback.ValidationError error = feedback.validate();
      if (error != null) {
        recordFeedbackTelemetry(feedback, error.getCode());
        throw new IllegalArgumentException(error.getMessage());
      }

      String mlApp = feedback.getMlApp();
      if (mlApp == null || mlApp.isEmpty()) {
        mlApp = defaultMLApp;
      }

      if (!this.feedbackProcessingWorker.addToQueue(new LLMObsFeedbackEvent(feedback, mlApp))) {
        recordFeedbackTelemetry(feedback, "queue_full");
        LOGGER.warn(
            "queue full, failed to add feedback, ml_app={}, {}={}, label={}",
            mlApp,
            feedback.getTargetType().getWireKey(),
            feedback.getTargetValue(),
            feedback.getLabel());
        return;
      }

      recordFeedbackTelemetry(feedback, null);
    }

    private static void recordFeedbackTelemetry(
        LLMObs.Feedback feedback, @Nullable String errorCode) {
      LLMObs.Feedback.MetricType metricType = feedback.getMetricType();
      LLMObs.Feedback.TargetType targetType = feedback.getTargetType();
      LLMObsMetricCollector.get()
          .recordFeedbackSubmitted(
              metricType == null ? null : metricType.toString(),
              targetType == null ? null : targetType.getWireKey(),
              errorCode);
    }
  }

  private static class LLMObsCustomEvalProcessor implements LLMObs.LLMObsEvalProcessor {
    private final String defaultMLApp;
    private final LLMObsIntakeWorker<LLMObsEval> evalProcessingWorker;

    public LLMObsCustomEvalProcessor(
        String defaultMLApp, SharedCommunicationObjects sco, Config config, LLMObsConfig llmObs) {

      this.defaultMLApp = defaultMLApp;
      this.evalProcessingWorker =
          new LLMObsIntakeWorker<>(
              "eval metrics",
              EVAL_METRIC_API_PATH,
              AgentThread.LLMOBS_EVALS_PROCESSOR,
              QUEUE_CAPACITY,
              FLUSH_INTERVAL_MS,
              TimeUnit.MILLISECONDS,
              sco,
              config,
              llmObs,
              LLMObsEval.batchSerializer());
      this.evalProcessingWorker.start();
    }

    @Override
    public void SubmitEvaluation(
        LLMObsSpan llmObsSpan, String label, double scoreValue, Map<String, Object> tags) {
      SubmitEvaluation(llmObsSpan, label, scoreValue, defaultMLApp, tags);
    }

    @Override
    public void SubmitEvaluation(
        LLMObsSpan llmObsSpan,
        String label,
        double scoreValue,
        String mlApp,
        Map<String, Object> tags) {
      if (llmObsSpan == null) {
        LOGGER.error("null llm obs span provided, eval not recorded");
        return;
      }

      if (mlApp == null || mlApp.isEmpty()) {
        mlApp = defaultMLApp;
      }
      String traceID = llmObsTraceId(llmObsSpan);
      long spanID = llmObsSpan.getSpanId();
      LLMObsEval.Score score =
          new LLMObsEval.Score(
              traceID, spanID, System.currentTimeMillis(), mlApp, label, tags, scoreValue);
      if (!this.evalProcessingWorker.addToQueue(score)) {
        LOGGER.warn(
            "queue full, failed to add score eval, ml_app={}, trace_id={}, span_id={}, label={}",
            mlApp,
            traceID,
            spanID,
            label);
      }
    }

    @Override
    public void SubmitEvaluation(
        LLMObsSpan llmObsSpan, String label, String categoricalValue, Map<String, Object> tags) {
      SubmitEvaluation(llmObsSpan, label, categoricalValue, defaultMLApp, tags);
    }

    @Override
    public void SubmitEvaluation(
        LLMObsSpan llmObsSpan,
        String label,
        String categoricalValue,
        String mlApp,
        Map<String, Object> tags) {
      if (llmObsSpan == null) {
        LOGGER.error("null llm obs span provided, eval not recorded");
        return;
      }

      if (mlApp == null || mlApp.isEmpty()) {
        mlApp = defaultMLApp;
      }
      String traceID = llmObsTraceId(llmObsSpan);
      long spanID = llmObsSpan.getSpanId();
      LLMObsEval.Categorical category =
          new LLMObsEval.Categorical(
              traceID, spanID, System.currentTimeMillis(), mlApp, label, tags, categoricalValue);
      if (!this.evalProcessingWorker.addToQueue(category)) {
        LOGGER.warn(
            "queue full, failed to add categorical eval, ml_app={}, trace_id={}, span_id={}, label={}",
            mlApp,
            traceID,
            spanID,
            label);
      }
    }

    /**
     * The LLMObs trace id to join the evaluation on. This is not the APM trace id: once a trace
     * crosses a process boundary the span adopts its caller's LLMObs trace id, and an evaluation
     * carrying the APM one would not join to the span it scores. Only {@link DDLLMObsSpan} tracks
     * it, so any other implementation falls back to the APM trace id, which is what it reports.
     */
    private static String llmObsTraceId(LLMObsSpan llmObsSpan) {
      return llmObsSpan instanceof DDLLMObsSpan
          ? ((DDLLMObsSpan) llmObsSpan).getLLMObsTraceId()
          : llmObsSpan.getTraceId().toHexString();
    }
  }

  private static class LLMObsManualSpanFactory implements LLMObs.LLMObsSpanFactory {

    private final String serviceName;
    private final WellKnownTags wellKnownTags;
    private final String defaultMlApp;
    private final LLMObsSampler sampler;

    /**
     * @param wellKnownTags the tags of the spans
     * @param defaultMlApp the ML application of the spans that name and inherit none
     * @param sampler the sampler of the LLM Observability traces
     */
    public LLMObsManualSpanFactory(
        WellKnownTags wellKnownTags, String defaultMlApp, LLMObsSampler sampler) {
      this.serviceName = wellKnownTags.getService().toString();
      this.wellKnownTags = wellKnownTags;
      this.defaultMlApp = defaultMlApp;
      this.sampler = sampler;
    }

    private DDLLMObsSpan span(
        String kind,
        String spanName,
        @Nullable String mlApp,
        @Nullable String sessionId,
        @Nullable String version) {
      return new DDLLMObsSpan(
          kind,
          spanName,
          mlApp,
          sessionId,
          this.serviceName,
          this.wellKnownTags,
          version,
          this.defaultMlApp,
          this.sampler);
    }

    @Override
    public LLMObsSpan startLLMSpan(
        String spanName,
        String modelName,
        String modelProvider,
        @Nullable String mlApp,
        @Nullable String sessionId) {

      DDLLMObsSpan span = span(Tags.LLMOBS_LLM_SPAN_KIND, spanName, mlApp, sessionId, null);

      if (modelName == null || modelName.isEmpty()) {
        modelName = CUSTOM_MODEL_VAL;
      }
      span.setTag(LLMObsTags.MODEL_NAME, modelName);

      if (modelProvider == null || modelProvider.isEmpty()) {
        modelProvider = CUSTOM_MODEL_VAL;
      }
      span.setTag(LLMObsTags.MODEL_PROVIDER, modelProvider);
      return span;
    }

    @Override
    public LLMObsSpan startAgentSpan(
        String spanName, @Nullable String mlApp, @Nullable String sessionId) {
      return startAgentSpan(spanName, mlApp, sessionId, null);
    }

    @Override
    public LLMObsSpan startAgentSpan(
        String spanName,
        @Nullable String mlApp,
        @Nullable String sessionId,
        @Nullable String version) {
      return span(Tags.LLMOBS_AGENT_SPAN_KIND, spanName, mlApp, sessionId, version);
    }

    @Override
    public LLMObsSpan startToolSpan(
        String spanName, @Nullable String mlApp, @Nullable String sessionId) {
      return span(Tags.LLMOBS_TOOL_SPAN_KIND, spanName, mlApp, sessionId, null);
    }

    @Override
    public LLMObsSpan startTaskSpan(
        String spanName, @Nullable String mlApp, @Nullable String sessionId) {
      return span(Tags.LLMOBS_TASK_SPAN_KIND, spanName, mlApp, sessionId, null);
    }

    @Override
    public LLMObsSpan startWorkflowSpan(
        String spanName, @Nullable String mlApp, @Nullable String sessionId) {
      return span(Tags.LLMOBS_WORKFLOW_SPAN_KIND, spanName, mlApp, sessionId, null);
    }

    @Override
    public LLMObsSpan startEmbeddingSpan(
        String spanName,
        @Nullable String mlApp,
        @Nullable String modelProvider,
        @Nullable String modelName,
        @Nullable String sessionId) {
      if (modelProvider == null) {
        modelProvider = "custom";
      }
      DDLLMObsSpan embeddingSpan =
          span(Tags.LLMOBS_EMBEDDING_SPAN_KIND, spanName, mlApp, sessionId, null);
      embeddingSpan.setTag(LLMObsTags.MODEL_PROVIDER, modelProvider);
      embeddingSpan.setTag(LLMObsTags.MODEL_NAME, modelName);
      return embeddingSpan;
    }

    public LLMObsSpan startRetrievalSpan(
        String spanName, @Nullable String mlApp, @Nullable String sessionId) {
      return span(Tags.LLMOBS_RETRIEVAL_SPAN_KIND, spanName, mlApp, sessionId, null);
    }
  }
}
