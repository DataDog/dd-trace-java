package datadog.trace.instrumentation.mcp_java;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;

public final class McpSpanData {
  public final AgentSpan span;
  public final String llmObsKind;
  public final String traceId;
  public final String mlApp;
  public final String sessionId;
  public final String agentVersion;
  public final String sampleRate;
  public final String samplingDecision;
  public final String parentAgentSpanId;
  public final String parentAgentName;

  public McpSpanData(
      AgentSpan span,
      String llmObsKind,
      String traceId,
      String mlApp,
      String sessionId,
      String agentVersion,
      String sampleRate,
      String samplingDecision,
      String parentAgentSpanId,
      String parentAgentName) {
    this.span = span;
    this.llmObsKind = llmObsKind;
    this.traceId = traceId;
    this.mlApp = mlApp;
    this.sessionId = sessionId;
    this.agentVersion = agentVersion;
    this.sampleRate = sampleRate;
    this.samplingDecision = samplingDecision;
    this.parentAgentSpanId = parentAgentSpanId;
    this.parentAgentName = parentAgentName;
  }

  public McpSpanData withSessionId(String newSessionId) {
    return new McpSpanData(
        span,
        llmObsKind,
        traceId,
        mlApp,
        newSessionId,
        agentVersion,
        sampleRate,
        samplingDecision,
        parentAgentSpanId,
        parentAgentName);
  }
}
