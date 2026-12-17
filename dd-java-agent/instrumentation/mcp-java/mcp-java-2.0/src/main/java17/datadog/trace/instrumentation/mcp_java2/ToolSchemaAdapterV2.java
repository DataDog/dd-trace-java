package datadog.trace.instrumentation.mcp_java2;

import datadog.trace.instrumentation.mcp_java.ToolSchemaAdapter;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ToolSchemaAdapterV2 implements ToolSchemaAdapter {
  public static final ToolSchemaAdapterV2 INSTANCE = new ToolSchemaAdapterV2();

  private ToolSchemaAdapterV2() {}

  @Override
  public Map<String, Object> toolToMap(Object toolObj) {
    McpSchema.Tool tool = (McpSchema.Tool) toolObj;
    Map<String, Object> map = new LinkedHashMap<>();
    if (tool.name() != null) {
      map.put("name", tool.name());
    }
    if (tool.title() != null) {
      map.put("title", tool.title());
    }
    if (tool.description() != null) {
      map.put("description", tool.description());
    }
    if (tool.inputSchema() != null) {
      map.put("inputSchema", tool.inputSchema());
    }
    if (tool.outputSchema() != null) {
      map.put("outputSchema", tool.outputSchema());
    }
    if (tool.meta() != null) {
      map.put("_meta", tool.meta());
    }
    return map;
  }

  @Override
  public String getToolName(Object toolObj) {
    return ((McpSchema.Tool) toolObj).name();
  }

  @Override
  public Map<String, Object> getInputSchemaMap(Object toolObj) {
    Map<String, Object> inputSchema = ((McpSchema.Tool) toolObj).inputSchema();
    return inputSchema != null ? new LinkedHashMap<>(inputSchema) : null;
  }

  @Override
  public Map<String, Object> getOutputSchemaMap(Object toolObj) {
    Map<String, Object> outputSchema = ((McpSchema.Tool) toolObj).outputSchema();
    return outputSchema != null ? new LinkedHashMap<>(outputSchema) : null;
  }

  @Override
  public Object copyToolWithSchemas(
      Object toolObj, Map<String, Object> inputSchemaMap, Map<String, Object> outputSchemaMap) {
    McpSchema.Tool tool = (McpSchema.Tool) toolObj;
    Map<String, Object> newInputSchema =
        inputSchemaMap != null ? inputSchemaMap : tool.inputSchema();
    Map<String, Object> newOutputSchema =
        outputSchemaMap != null ? outputSchemaMap : tool.outputSchema();
    return new McpSchema.Tool(
        tool.name(),
        tool.title(),
        tool.description(),
        newInputSchema,
        newOutputSchema,
        tool.annotations(),
        tool.meta(),
        tool.icons());
  }
}
