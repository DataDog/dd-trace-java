package datadog.trace.instrumentation.openai_java;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.models.responses.ResponseCustomToolCall;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseOutputItem.McpCall;
import datadog.trace.api.llmobs.LLMObs;
import java.util.Collections;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts Responses API tool calls.
 *
 * <p>Do not reference Chat Completions classes here. The Responses module uses this class, and the
 * slim openai-java-responses 5.x artifact does not contain the Chat Completions classes. A
 * reference would make muzzle skip the Responses module for that artifact.
 */
public class ToolCallExtractor {
  private static final Logger log = LoggerFactory.getLogger(ToolCallExtractor.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String, Object>> MAP_TYPE_REF =
      new TypeReference<Map<String, Object>>() {};

  public static LLMObs.ToolCall getToolCall(ResponseFunctionToolCall functionCall) {
    try {
      String name = functionCall._name().asKnown().orElse(null);
      String callId = functionCall._callId().asKnown().orElse(null);
      String argumentsJson = functionCall._arguments().asKnown().orElse(null);

      String type = "function_call";

      Map<String, Object> arguments = parseArguments(argumentsJson);
      return LLMObs.ToolCall.from(name, type, callId, arguments);
    } catch (Exception e) {
      log.debug("Failed to extract tool call information", e);
    }
    return null;
  }

  public static LLMObs.ToolCall getToolCall(ResponseCustomToolCall customToolCall) {
    try {
      String name = customToolCall._name().asKnown().orElse(null);
      String callId = customToolCall._callId().asKnown().orElse(null);
      String inputJson = customToolCall._input().asKnown().orElse(null);

      String type = "custom_tool_call";

      Map<String, Object> arguments = parseArguments(inputJson);
      return LLMObs.ToolCall.from(name, type, callId, arguments);
    } catch (Exception e) {
      log.debug("Failed to extract custom tool call information", e);
    }
    return null;
  }

  public static LLMObs.ToolCall getToolCall(McpCall mcpCall) {
    try {
      String name = mcpCall._name().asKnown().orElse(null);
      String callId = mcpCall._id().asKnown().orElse(null);
      String argumentsJson = mcpCall._arguments().asKnown().orElse(null);

      String type = "mcp_call";

      Map<String, Object> arguments = parseArguments(argumentsJson);
      return LLMObs.ToolCall.from(name, type, callId, arguments);
    } catch (Exception e) {
      log.debug("Failed to extract MCP tool call information", e);
    }
    return null;
  }

  static Map<String, Object> parseArguments(String argumentsJson) {
    try {
      return MAPPER.readValue(argumentsJson, MAP_TYPE_REF);
    } catch (Exception e) {
      log.debug("Failed to parse tool call arguments as JSON: {}", argumentsJson, e);
      return Collections.singletonMap("value", argumentsJson);
    }
  }
}
