package datadog.trace.instrumentation.mcp_java;

import datadog.trace.api.llmobs.LLMObsTags;

public final class McpCommonTags {
  public static final String INTEGRATION = "mcp";
  public static final String INSTRUMENTATION_NAME = "mcp-java";

  public static final String TAG_PREFIX = "_ml_obs_tag.";
  public static final String SPAN_KIND = TAG_PREFIX + "span.kind";
  public static final String NAME = TAG_PREFIX + LLMObsTags.NAME;
  public static final String INTENT = TAG_PREFIX + LLMObsTags.INTENT;
  public static final String INPUT = TAG_PREFIX + "input";
  public static final String OUTPUT = TAG_PREFIX + "output";
  public static final String METADATA = TAG_PREFIX + LLMObsTags.METADATA;

  public static final String ML_APP = TAG_PREFIX + LLMObsTags.ML_APP;
  public static final String INTEGRATION_TAG = TAG_PREFIX + "integration";
  public static final String VERSION = TAG_PREFIX + "version";
  public static final String DDTRACE_VERSION = TAG_PREFIX + "ddtrace.version";
  public static final String SOURCE = TAG_PREFIX + "source";

  public static final String ERROR = TAG_PREFIX + "error";
  public static final String ERROR_TYPE = TAG_PREFIX + "error_type";

  public static final String ENV = TAG_PREFIX + "env";
  public static final String SERVICE = TAG_PREFIX + "service";
  public static final String TRACE_ID = TAG_PREFIX + "trace_id";
  public static final String PARENT_ID = TAG_PREFIX + "parent_id";
  public static final String SESSION_ID = TAG_PREFIX + LLMObsTags.SESSION_ID;
  public static final String AGENT_VERSION = TAG_PREFIX + LLMObsTags.AGENT_VERSION;
  public static final String SAMPLE_RATE = TAG_PREFIX + "sample_rate";
  public static final String SAMPLING_DECISION = TAG_PREFIX + "sampling_decision";
  public static final String PAGENT_SPAN_ID = TAG_PREFIX + LLMObsTags.PAGENT_SPAN_ID;
  public static final String PAGENT_NAME = TAG_PREFIX + LLMObsTags.PAGENT_NAME;

  public static final String MCP_SERVER_NAME = "mcp_server_name";
  public static final String MCP_SERVER_VERSION = "mcp_server_version";
  public static final String MCP_SERVER_TITLE = "mcp_server_title";
  public static final String MCP_TOOL_KIND = "mcp_tool_kind";
  public static final String MCP_TOOL = "mcp_tool";
  public static final String MCP_METHOD = "mcp_method";
  public static final String MCP_SESSION_ID = "mcp_session_id";
  public static final String MCP_CLIENT_NAME = "mcp_client_name";
  public static final String MCP_CLIENT_TITLE = "mcp_client_title";
  public static final String MCP_CLIENT_VERSION = "mcp_client_version";
  public static final String CLIENT_NAME = "client_name";
  public static final String CLIENT_VERSION = "client_version";

  public static final String DD_TRACE_CONTEXT_META_KEY = "_dd_trace_context";
  public static final String MCP_RESERVED_META_KEY_PREFIX = "io.modelcontextprotocol/";
  public static final String DEFAULT_TOOL_ERROR_MESSAGE = "tool resulted in an error";
  public static final String TOOL_ERROR_TYPE = "ToolError";
  public static final int MAX_CLIENT_INFO_TAG_LENGTH = 256;

  public static final String CLIENT_SESSION_OPERATION = "mcp.client.session";
  public static final String CLIENT_INITIALIZE_OPERATION = "mcp.client.initialize";
  public static final String CLIENT_LIST_TOOLS_OPERATION = "mcp.client.list_tools";
  public static final String CLIENT_TOOL_CALL_OPERATION = "mcp.client.call_tool";
  public static final String SERVER_REQUEST_OPERATION_PREFIX = "mcp.";

  private McpCommonTags() {}
}
