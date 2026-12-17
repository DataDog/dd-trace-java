package datadog.trace.instrumentation.mcp_java;

import java.util.Map;

public interface ToolSchemaAdapter {
  Map<String, Object> toolToMap(Object tool);

  String getToolName(Object tool);

  Map<String, Object> getInputSchemaMap(Object tool);

  Map<String, Object> getOutputSchemaMap(Object tool);

  Object copyToolWithSchemas(
      Object tool, Map<String, Object> inputSchema, Map<String, Object> outputSchema);
}
