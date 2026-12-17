package datadog.trace.instrumentation.mcp_java;

import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class McpSchemaSerializer {
  private McpSchemaSerializer() {}

  public static boolean isToolError(McpSchema.CallToolResult result) {
    return result != null && Boolean.TRUE.equals(result.isError());
  }

  public static String getToolErrorMessage(McpSchema.CallToolResult result) {
    if (result == null || result.content() == null) {
      return null;
    }
    for (McpSchema.Content item : result.content()) {
      if (item instanceof McpSchema.TextContent) {
        String text = ((McpSchema.TextContent) item).text();
        if (text != null && !text.isEmpty()) {
          return text;
        }
      }
    }
    return null;
  }

  public static Map<String, Object> serializeClientToolResult(McpSchema.CallToolResult result) {
    List<Map<String, Object>> processedContent = new ArrayList<>();
    if (result.content() != null) {
      for (McpSchema.Content item : result.content()) {
        if (item instanceof McpSchema.TextContent) {
          processedContent.add(serializeTextContent((McpSchema.TextContent) item));
        }
      }
    }
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("content", processedContent);
    map.put("isError", isToolError(result));
    return map;
  }

  public static Map<String, Object> serializeTextContent(McpSchema.TextContent item) {
    Map<String, Object> block = new LinkedHashMap<>();
    block.put("type", "text");
    block.put("annotations", serializeAnnotations(item.annotations()));
    block.put("meta", item.meta() != null ? item.meta() : Collections.emptyMap());
    block.put("text", item.text() != null ? item.text() : "");
    return block;
  }

  public static Map<String, Object> serializeAnnotations(McpSchema.Annotations ann) {
    if (ann == null) {
      return Collections.emptyMap();
    }
    Map<String, Object> map = new LinkedHashMap<>();
    if (ann.audience() != null) {
      List<String> audience = new ArrayList<>();
      for (McpSchema.Role role : ann.audience()) {
        audience.add(role != null ? role.name().toLowerCase() : null);
      }
      map.put("audience", audience);
    }
    if (ann.priority() != null) {
      map.put("priority", ann.priority());
    }
    if (ann.lastModified() != null) {
      map.put("lastModified", ann.lastModified());
    }
    return map;
  }

  public static Map<String, Object> serializeInitializeResult(McpSchema.InitializeResult result) {
    Map<String, Object> map = new LinkedHashMap<>();
    if (result.protocolVersion() != null) {
      map.put("protocolVersion", result.protocolVersion());
    }
    if (result.serverInfo() != null) {
      map.put("serverInfo", serializeImplementation(result.serverInfo()));
    }
    if (result.instructions() != null) {
      map.put("instructions", result.instructions());
    }
    if (result.meta() != null) {
      map.put("_meta", result.meta());
    }
    return map;
  }

  public static Map<String, Object> serializeImplementation(McpSchema.Implementation impl) {
    Map<String, Object> map = new LinkedHashMap<>();
    if (impl.name() != null) {
      map.put("name", impl.name());
    }
    if (impl.title() != null) {
      map.put("title", impl.title());
    }
    if (impl.version() != null) {
      map.put("version", impl.version());
    }
    return map;
  }

  public static Map<String, Object> serializeListToolsResult(
      McpSchema.ListToolsResult result, ToolSchemaAdapter adapter) {
    Map<String, Object> map = new LinkedHashMap<>();
    List<Map<String, Object>> tools = new ArrayList<>();
    if (result.tools() != null) {
      for (Object tool : result.tools()) {
        tools.add(adapter.toolToMap(tool));
      }
    }
    map.put("tools", tools);
    if (result.nextCursor() != null) {
      map.put("nextCursor", result.nextCursor());
    }
    if (result.meta() != null) {
      map.put("_meta", result.meta());
    }
    return map;
  }

  public static Map<String, Object> serializeCallToolResult(McpSchema.CallToolResult result) {
    Map<String, Object> map = new LinkedHashMap<>();
    List<Map<String, Object>> content = new ArrayList<>();
    if (result.content() != null) {
      for (McpSchema.Content item : result.content()) {
        if (item instanceof McpSchema.TextContent) {
          content.add(serializeTextContent((McpSchema.TextContent) item));
        } else if (item != null) {
          Map<String, Object> other = new LinkedHashMap<>();
          other.put("type", item.type());
          content.add(other);
        }
      }
    }
    map.put("content", content);
    map.put("isError", isToolError(result));
    if (result.structuredContent() != null) {
      map.put("structuredContent", result.structuredContent());
    }
    if (result.meta() != null) {
      map.put("_meta", result.meta());
    }
    return map;
  }
}
