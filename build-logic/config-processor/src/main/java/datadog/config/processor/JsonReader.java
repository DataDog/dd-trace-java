package datadog.config.processor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads JSON text: objects as maps in document order, arrays as lists, and strings, numbers,
 * booleans and {@code null} as themselves. It covers what the declaration file needs, so the
 * processor has no dependency.
 */
final class JsonReader {
  private final String text;
  private int position;

  private JsonReader(String text) {
    this.text = text;
  }

  /**
   * Reads a JSON document.
   *
   * @param text the JSON text
   * @return a {@link Map}, {@link List}, {@link String}, {@link BigDecimal}, {@link Boolean}, or
   *     {@code null}
   * @throws IllegalArgumentException if the text is not valid JSON
   */
  static Object read(String text) {
    JsonReader reader = new JsonReader(text);
    Object value = reader.value();
    reader.skipWhitespace();
    if (reader.position != text.length()) {
      throw reader.error("unexpected content");
    }
    return value;
  }

  private Object value() {
    skipWhitespace();
    if (this.position >= this.text.length()) {
      throw error("unexpected end");
    }
    switch (this.text.charAt(this.position)) {
      case '{':
        return object();
      case '[':
        return array();
      case '"':
        return string();
      case 't':
        return literal("true", Boolean.TRUE);
      case 'f':
        return literal("false", Boolean.FALSE);
      case 'n':
        return literal("null", null);
      default:
        return number();
    }
  }

  private Map<String, Object> object() {
    Map<String, Object> object = new LinkedHashMap<>();
    this.position++;
    if (next('}')) {
      return object;
    }
    do {
      skipWhitespace();
      if (this.position >= this.text.length() || this.text.charAt(this.position) != '"') {
        throw error("expected a member name");
      }
      String name = string();
      expect(':');
      object.put(name, value());
    } while (next(','));
    expect('}');
    return object;
  }

  private List<Object> array() {
    List<Object> array = new ArrayList<>();
    this.position++;
    if (next(']')) {
      return array;
    }
    do {
      array.add(value());
    } while (next(','));
    expect(']');
    return array;
  }

  private String string() {
    StringBuilder string = new StringBuilder();
    this.position++;
    while (this.position < this.text.length()) {
      char c = this.text.charAt(this.position++);
      if (c == '"') {
        return string.toString();
      }
      if (c != '\\') {
        string.append(c);
        continue;
      }
      if (this.position >= this.text.length()) {
        break;
      }
      char escaped = this.text.charAt(this.position++);
      switch (escaped) {
        case '"':
        case '\\':
        case '/':
          string.append(escaped);
          break;
        case 'b':
          string.append('\b');
          break;
        case 'f':
          string.append('\f');
          break;
        case 'n':
          string.append('\n');
          break;
        case 'r':
          string.append('\r');
          break;
        case 't':
          string.append('\t');
          break;
        case 'u':
          if (this.position + 4 > this.text.length()) {
            throw error("truncated unicode escape");
          }
          try {
            string.append(
                (char) Integer.parseInt(this.text.substring(this.position, this.position + 4), 16));
          } catch (NumberFormatException e) {
            throw error("invalid unicode escape");
          }
          this.position += 4;
          break;
        default:
          throw error("invalid escape \\" + escaped);
      }
    }
    throw error("unterminated string");
  }

  private Object literal(String literal, Object value) {
    if (!this.text.startsWith(literal, this.position)) {
      throw error("unexpected character");
    }
    this.position += literal.length();
    return value;
  }

  private BigDecimal number() {
    int start = this.position;
    while (this.position < this.text.length()
        && "+-.eE0123456789".indexOf(this.text.charAt(this.position)) >= 0) {
      this.position++;
    }
    try {
      return new BigDecimal(this.text.substring(start, this.position));
    } catch (NumberFormatException e) {
      this.position = start;
      throw error("unexpected character");
    }
  }

  private boolean next(char c) {
    skipWhitespace();
    if (this.position < this.text.length() && this.text.charAt(this.position) == c) {
      this.position++;
      return true;
    }
    return false;
  }

  private void expect(char c) {
    if (!next(c)) {
      throw error("expected '" + c + "'");
    }
  }

  private void skipWhitespace() {
    while (this.position < this.text.length()
        && Character.isWhitespace(this.text.charAt(this.position))) {
      this.position++;
    }
  }

  private IllegalArgumentException error(String problem) {
    int line = 1;
    for (int i = 0; i < Math.min(this.position, this.text.length()); i++) {
      if (this.text.charAt(i) == '\n') {
        line++;
      }
    }
    return new IllegalArgumentException("Invalid JSON at line " + line + ": " + problem);
  }
}
