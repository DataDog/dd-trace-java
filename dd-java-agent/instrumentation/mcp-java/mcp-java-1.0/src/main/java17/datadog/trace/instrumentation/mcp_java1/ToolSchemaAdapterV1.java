package datadog.trace.instrumentation.mcp_java1;

import datadog.trace.instrumentation.mcp_java.ToolSchemaAdapter;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ToolSchemaAdapterV1 implements ToolSchemaAdapter {
  public static final ToolSchemaAdapterV1 INSTANCE = new ToolSchemaAdapterV1();

  private ToolSchemaAdapterV1() {}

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
    Map<String, Object> inputSchema = jsonSchemaToMap(tool.inputSchema());
    if (inputSchema != null) {
      map.put("inputSchema", inputSchema);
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
    return jsonSchemaToMap(((McpSchema.Tool) toolObj).inputSchema());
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
    McpSchema.JsonSchema newInputSchema =
        inputSchemaMap != null ? mapToJsonSchema(inputSchemaMap) : tool.inputSchema();
    Map<String, Object> newOutputSchema =
        outputSchemaMap != null ? outputSchemaMap : tool.outputSchema();
    return new McpSchema.Tool(
        tool.name(),
        tool.title(),
        tool.description(),
        newInputSchema,
        newOutputSchema,
        tool.annotations(),
        tool.meta());
  }

  private static Map<String, Object> jsonSchemaToMap(McpSchema.JsonSchema schema) {
    if (schema == null) {
      return null;
    }
    Map<String, Object> map = new LinkedHashMap<>();
    if (schema.type() != null) {
      map.put("type", schema.type());
    }
    if (schema.properties() != null) {
      map.put("properties", new LinkedHashMap<>(schema.properties()));
    }
    if (schema.required() != null) {
      map.put("required", new ArrayList<>(schema.required()));
    }
    if (schema.additionalProperties() != null) {
      map.put("additionalProperties", schema.additionalProperties());
    }
    if (schema.defs() != null) {
      map.put("$defs", new LinkedHashMap<>(schema.defs()));
    }
    if (schema.definitions() != null) {
      map.put("definitions", new LinkedHashMap<>(schema.definitions()));
    }
    return map;
  }

  @SuppressWarnings("unchecked")
  private static McpSchema.JsonSchema mapToJsonSchema(Map<String, Object> map) {
    String type = map.get("type") instanceof String ? (String) map.get("type") : null;
    Map<String, Object> properties =
        map.get("properties") instanceof Map<?, ?>
            ? new LinkedHashMap<>((Map<String, Object>) map.get("properties"))
            : null;
    List<String> required = null;
    if (map.get("required") instanceof List<?>) {
      required = new ArrayList<>();
      for (Object item : (List<?>) map.get("required")) {
        if (item instanceof String) {
          required.add((String) item);
        }
      }
    }
    Boolean additionalProperties =
        map.get("additionalProperties") instanceof Boolean
            ? (Boolean) map.get("additionalProperties")
            : null;
    Map<String, Object> defs =
        map.get("$defs") instanceof Map<?, ?>
            ? new LinkedHashMap<>((Map<String, Object>) map.get("$defs"))
            : null;
    Map<String, Object> definitions =
        map.get("definitions") instanceof Map<?, ?>
            ? new LinkedHashMap<>((Map<String, Object>) map.get("definitions"))
            : null;
    return new McpSchema.JsonSchema(
        type, properties, required, additionalProperties, defs, definitions);
  }
}
