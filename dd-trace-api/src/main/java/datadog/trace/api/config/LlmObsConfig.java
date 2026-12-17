package datadog.trace.api.config;

/**
 * Constant with names of configuration options for LLM Observability. (EXPERIMENTAL AND SUBJECT TO
 * CHANGE)
 */
public final class LlmObsConfig {

  public static final String LLMOBS_ENABLED = "llmobs.enabled";

  public static final String LLMOBS_ML_APP = "llmobs.ml.app";

  public static final String LLMOBS_AGENTLESS_ENABLED = "llmobs.agentless.enabled";

  public static final String LLMOBS_SAMPLE_RATE = "llmobs.sample.rate";

  public static final String MCP_DISTRIBUTED_TRACING = "mcp.distributed.tracing";

  public static final String MCP_ENRICHMENT_ENABLED = "mcp.enrichment.enabled";

  public static final String MCP_CAPTURE_INTENT = "mcp.capture.intent";

  private LlmObsConfig() {}
}
