package datadog.trace.instrumentation.mcp_java;

import java.lang.reflect.Array;
import java.util.LinkedHashMap;
import java.util.Map;

public final class McpJsonUtils {
  private static final int MAX_DEPTH = 32;

  private McpJsonUtils() {}

  public static String toJson(Object value) {
    StringBuilder sb = new StringBuilder();
    appendJson(sb, value, 0);
    return sb.toString();
  }

  private static void appendJson(StringBuilder sb, Object value, int depth) {
    if (value == null) {
      sb.append("null");
      return;
    }
    if (depth > MAX_DEPTH) {
      appendString(sb, String.valueOf(value));
      return;
    }
    if (value instanceof String) {
      appendString(sb, (String) value);
    } else if (value instanceof Boolean) {
      sb.append(((Boolean) value) ? "true" : "false");
    } else if (value instanceof Number) {
      Number num = (Number) value;
      double d = num.doubleValue();
      if (Double.isNaN(d) || Double.isInfinite(d)) {
        sb.append("null");
      } else {
        sb.append(num);
      }
    } else if (value instanceof Map<?, ?>) {
      sb.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        appendString(sb, String.valueOf(entry.getKey()));
        sb.append(':');
        appendJson(sb, entry.getValue(), depth + 1);
      }
      sb.append('}');
    } else if (value instanceof Iterable<?>) {
      sb.append('[');
      boolean first = true;
      for (Object item : (Iterable<?>) value) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        appendJson(sb, item, depth + 1);
      }
      sb.append(']');
    } else if (value.getClass().isArray()) {
      sb.append('[');
      int len = Array.getLength(value);
      for (int i = 0; i < len; i++) {
        if (i > 0) {
          sb.append(',');
        }
        appendJson(sb, Array.get(value, i), depth + 1);
      }
      sb.append(']');
    } else {
      appendString(sb, String.valueOf(value));
    }
  }

  private static void appendString(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          sb.append("\\\"");
          break;
        case '\\':
          sb.append("\\\\");
          break;
        case '\b':
          sb.append("\\b");
          break;
        case '\f':
          sb.append("\\f");
          break;
        case '\n':
          sb.append("\\n");
          break;
        case '\r':
          sb.append("\\r");
          break;
        case '\t':
          sb.append("\\t");
          break;
        default:
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
          break;
      }
    }
    sb.append('"');
  }

  public static Object scrubServerParams(Object params) {
    if (!(params instanceof Map<?, ?>)) {
      return params;
    }
    Map<?, ?> rawMap = (Map<?, ?>) params;
    Map<String, Object> copy = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
      String key = String.valueOf(entry.getKey());
      Object val = entry.getValue();
      if ("_meta".equals(key) && val instanceof Map<?, ?>) {
        Map<String, Object> scrubbedMeta = new LinkedHashMap<>();
        for (Map.Entry<?, ?> metaEntry : ((Map<?, ?>) val).entrySet()) {
          String metaKey = String.valueOf(metaEntry.getKey());
          if (!McpCommonTags.DD_TRACE_CONTEXT_META_KEY.equals(metaKey)
              && !metaKey.startsWith(McpCommonTags.MCP_RESERVED_META_KEY_PREFIX)) {
            scrubbedMeta.put(metaKey, metaEntry.getValue());
          }
        }
        if (!scrubbedMeta.isEmpty()) {
          copy.put(key, scrubbedMeta);
        }
      } else {
        copy.put(key, val);
      }
    }
    return copy;
  }
}
