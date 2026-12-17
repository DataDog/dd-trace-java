package datadog.trace.instrumentation.mcp_java;

import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.DDTags;
import datadog.trace.api.DDTraceApiInfo;
import datadog.trace.api.WellKnownTags;
import datadog.trace.api.llmobs.GenAiApmTags;
import datadog.trace.api.llmobs.LLMObsContext;
import datadog.trace.api.llmobs.LLMObsParent;
import datadog.trace.api.llmobs.LLMObsSampler;
import datadog.trace.api.llmobs.LLMObsTraceId;
import datadog.trace.api.telemetry.LLMObsMetricCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.BaseDecorator;
import java.util.Map;

public class McpDecorator extends BaseDecorator {
  public static final McpDecorator DECORATE = new McpDecorator();

  private static final CharSequence COMPONENT_NAME =
      UTF8BytesString.create(McpCommonTags.INTEGRATION);

  public McpSpanData startSpan(
      CharSequence operationName,
      String spanKindTag,
      String llmObsKind,
      String llmObsName,
      AgentSpanContext explicitParent,
      McpSpanData fallbackLlmObsParent) {
    AgentTracer.SpanBuilder builder =
        AgentTracer.get().buildSpan(McpCommonTags.INSTRUMENTATION_NAME, operationName);
    if (explicitParent != null) {
      builder.asChildOf(explicitParent);
    } else if (AgentTracer.activeSpan() == null && fallbackLlmObsParent != null) {
      builder.asChildOf(fallbackLlmObsParent.span.spanContext());
    }

    AgentSpan span = builder.start();
    afterStart(span);
    span.setTag(Tags.SPAN_KIND, spanKindTag);

    Config config = Config.get();
    if (!config.isLlmObsEnabled()) {
      return new McpSpanData(span, llmObsKind, null, null, null, null, null, null, null, null);
    }

    span.setSpanType(InternalSpanTypes.LLMOBS);

    for (Map.Entry<String, String> entry : config.getGlobalTags().entrySet()) {
      span.setTag(McpCommonTags.TAG_PREFIX + entry.getKey(), entry.getValue());
    }

    WellKnownTags wellKnownTags = config.getWellKnownTags();
    span.setTag(McpCommonTags.ENV, wellKnownTags.getEnv());
    span.setTag(McpCommonTags.SERVICE, wellKnownTags.getService());
    span.setTag(McpCommonTags.VERSION, wellKnownTags.getVersion());
    span.setTag(McpCommonTags.DDTRACE_VERSION, DDTraceApiInfo.VERSION);
    span.setTag(McpCommonTags.SOURCE, "integration");
    span.setTag(McpCommonTags.INTEGRATION_TAG, McpCommonTags.INTEGRATION);
    span.setTag(McpCommonTags.SPAN_KIND, llmObsKind);
    if (llmObsName != null && !llmObsName.isEmpty()) {
      span.setTag(McpCommonTags.NAME, llmObsName);
    }

    LLMObsParent parent = LLMObsParent.resolve(span);
    String parentId;
    String traceId;
    String mlApp;
    String sessionId;
    String agentVersion;
    String sampleRate;
    String samplingDecision;
    String parentAgentSpanId;
    String parentAgentName;

    if (parent.isRoot()
        && fallbackLlmObsParent != null
        && fallbackLlmObsParent.span.getTraceId().equals(span.getTraceId())) {
      parentId = String.valueOf(fallbackLlmObsParent.span.getSpanId());
      traceId = fallbackLlmObsParent.traceId;
      mlApp = fallbackLlmObsParent.mlApp;
      sessionId = fallbackLlmObsParent.sessionId;
      agentVersion = fallbackLlmObsParent.agentVersion;
      sampleRate = fallbackLlmObsParent.sampleRate;
      samplingDecision = fallbackLlmObsParent.samplingDecision;
      parentAgentSpanId = fallbackLlmObsParent.parentAgentSpanId;
      parentAgentName = fallbackLlmObsParent.parentAgentName;
    } else {
      parentId = parent.parentId;
      traceId = parent.traceId;
      mlApp = parent.mlApp;
      sessionId = parent.sessionId;
      agentVersion = parent.agentVersion;
      sampleRate = parent.sampleRate;
      samplingDecision = parent.samplingDecision;
      parentAgentSpanId = parent.parentAgentSpanId;
      parentAgentName = parent.parentAgentName;
      if (parent.isRoot()) {
        LLMObsSampler sampler = LLMObsSampler.fromConfig();
        sampleRate = sampler.formattedRate();
        samplingDecision = sampler.decide(span.getTraceId());
      }
    }

    if (traceId == null || traceId.isEmpty()) {
      traceId = LLMObsTraceId.format(span.getTraceId());
    }
    if (mlApp == null || mlApp.isEmpty()) {
      mlApp = config.getLlmObsMlApp();
    }

    span.setTag(McpCommonTags.PARENT_ID, parentId);
    span.setTag(McpCommonTags.TRACE_ID, traceId);
    span.setTag(McpCommonTags.ML_APP, mlApp);
    if (sessionId != null && !sessionId.isEmpty()) {
      span.setTag(McpCommonTags.SESSION_ID, sessionId);
    }
    if (agentVersion != null && !agentVersion.isEmpty()) {
      span.setTag(McpCommonTags.AGENT_VERSION, agentVersion);
    }
    if (parentAgentSpanId != null && !parentAgentSpanId.isEmpty()) {
      span.setTag(McpCommonTags.PAGENT_SPAN_ID, parentAgentSpanId);
      if (parentAgentName != null && !parentAgentName.isEmpty()) {
        span.setTag(McpCommonTags.PAGENT_NAME, parentAgentName);
      }
    }
    if (samplingDecision != null && sampleRate != null) {
      span.setTag(McpCommonTags.SAMPLING_DECISION, samplingDecision);
      span.setTag(McpCommonTags.SAMPLE_RATE, sampleRate);
    }

    return new McpSpanData(
        span,
        llmObsKind,
        traceId,
        mlApp,
        sessionId,
        agentVersion,
        sampleRate,
        samplingDecision,
        parentAgentSpanId,
        parentAgentName);
  }

  public ContextScope activate(McpSpanData data) {
    ContextScope apmScope = AgentTracer.activateSpan(data.span);
    if (!Config.get().isLlmObsEnabled()) {
      return apmScope;
    }
    ContextScope llmScope =
        LLMObsContext.attach(
            data.span.spanContext(),
            data.traceId,
            data.mlApp,
            data.sessionId,
            data.agentVersion,
            data.sampleRate,
            data.samplingDecision,
            data.parentAgentSpanId,
            data.parentAgentName);
    return new CompositeContextScope(llmScope, apmScope);
  }

  public void setLlmObsTag(AgentSpan span, String key, Object value) {
    if (Config.get().isLlmObsEnabled() && value != null) {
      span.setTag(McpCommonTags.TAG_PREFIX + key, value);
    }
  }

  public void setInput(AgentSpan span, Object value) {
    if (Config.get().isLlmObsEnabled() && value != null) {
      span.setTag(McpCommonTags.INPUT, McpJsonUtils.toJson(value));
    }
  }

  public void setOutput(AgentSpan span, Object value) {
    if (Config.get().isLlmObsEnabled() && value != null) {
      span.setTag(McpCommonTags.OUTPUT, McpJsonUtils.toJson(value));
    }
  }

  public void setToolError(AgentSpan span, String errorType, String errorMessage) {
    span.setError(true);
    if (errorType != null && !errorType.isEmpty()) {
      span.setTag(DDTags.ERROR_TYPE, errorType);
    }
    if (errorMessage != null && !errorMessage.isEmpty()) {
      span.setTag(DDTags.ERROR_MSG, errorMessage);
    }
  }

  public void finishSpan(McpSpanData data, Throwable err) {
    AgentSpan span = data.span;
    if (err != null) {
      onError(span, err);
    }
    if (Config.get().isLlmObsEnabled()) {
      span.setTag(McpCommonTags.ERROR, span.isError() ? 1 : 0);
      span.setTag(McpCommonTags.ERROR_TYPE, span.getTag(DDTags.ERROR_TYPE));
      GenAiApmTags.apply(span);
      if (data.llmObsKind != null) {
        boolean isRootSpan = span.getLocalRootSpan() == span;
        LLMObsMetricCollector.get()
            .recordSpanFinished(
                McpCommonTags.INTEGRATION,
                data.llmObsKind,
                isRootSpan,
                true,
                span.isError(),
                false);
      }
    } else {
      GenAiApmTags.apply(span, data.llmObsKind, null, Config.get().getLlmObsMlApp());
    }
    beforeFinish(span);
    span.finish();
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {McpCommonTags.INSTRUMENTATION_NAME, McpCommonTags.INTEGRATION};
  }

  @Override
  protected CharSequence spanType() {
    return null;
  }

  @Override
  protected CharSequence component() {
    return COMPONENT_NAME;
  }

  private static final class CompositeContextScope implements ContextScope {
    private final ContextScope first;
    private final ContextScope second;

    private CompositeContextScope(ContextScope first, ContextScope second) {
      this.first = first;
      this.second = second;
    }

    @Override
    public datadog.context.Context context() {
      return first.context();
    }

    @Override
    public void close() {
      try {
        first.close();
      } finally {
        second.close();
      }
    }
  }
}
