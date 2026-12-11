package datadog.json;

import static datadog.json.SafeJsonStructure.MAX_DEPTH;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.Scenario;
import org.tabletest.junit.TableTest;

class JsonMapperTest {
  @TableTest({
      "Scenario       | Input                              | Expected                    "
      + "                           ",
      "null input     |                                    | '{}'                        "
      + "                           ",
      "empty map      | [:]                                | '{}'                        "
      + "                           ",
      "single entry   | [key1: value1]                     | '{\"key1\":\"value1\"}'     "
      + "                           ",
      "two entries    | [key1: value1, key2: value2]       | '{\"key1\":\"value1\","
      + "\"key2\":\"value2\"}'            ",
      "quoted entries | [key1: va\"lu\"e1, ke\"y2: value2] | '{\"key1\":"
      + "\"va\\\"lu\\\"e1\",\"ke\\\"y2\":\"value2\"}'"
  })
  @ParameterizedTest(name = "test mapping to JSON object: {0}")
  @MethodSource("testMappingToJsonObjectArguments")
  void testMappingToJsonObject(
      @Scenario String ignoredScenario,
      Map<String, Object> input,
      String expected
  ) throws IOException {
    String json = JsonMapper.toJson(input);
    assertEquals(expected, json);

    Map<String, Object> parsed = JsonMapper.fromJsonToMap(json);
    if (input == null) {
      assertEquals(emptyMap(), parsed);
    } else {
      assertEquals(input.size(), parsed.size());
      for (Map.Entry<String, Object> entry : input.entrySet()) {
        String expectedKey = entry.getKey();
        Object expectedValue = entry.getValue();
        assertTrue(parsed.containsKey(expectedKey));
        Object parsedValue = parsed.get(expectedKey);
        if (expectedValue instanceof UnsupportedType) {
          assertEquals(expectedValue.toString(), parsedValue);
        } else if (expectedValue instanceof Float) {
          assertInstanceOf(Double.class, parsedValue);
          assertEquals((Float) expectedValue, (Double) parsedValue, 0.001);
        } else {
          assertEquals(expectedValue, parsedValue);
        }
      }
    }
  }

  static Stream<Arguments> testMappingToJsonObjectArguments() {
    Map<String, Object> complexMap = new LinkedHashMap<>();
    complexMap.put("key1", null);
    complexMap.put("key2", "bar");
    complexMap.put("key3", 3);
    complexMap.put("key4", 3456789123L);
    complexMap.put("key5", 3.142f);
    complexMap.put("key6", Math.PI);
    complexMap.put("key7", true);
    complexMap.put("key8", new UnsupportedType());

    return Stream.of(
        arguments(
            "complex map",
            complexMap,
            "{\"key1\":null,\"key2\":\"bar\",\"key3\":3,\"key4\":3456789123,\"key5\":3.142,"
            + "\"key6\":3.141592653589793,\"key7\":true,\"key8\":\"toString\"}"
        )
    );
  }

  @TableTest({
    "Scenario | Map                          | Expected                                   ",
    "null     |                              | '{}'                                       ",
    "empty    | [:]                          | '{}'                                       ",
    "default  | [key1: value1, key2: value2] | '{\"key1\":\"value1\",\"key2\":\"value2\"}'"
  })
  void testWritingAsJsonValue(
      @Scenario String ignoredScenario,
      Map<String, Object> map,
      String expected
  ) {
    try (JsonWriter writer = new JsonWriter()) {
      writer.beginObject();
      writer.name("map");
      JsonMapper.writeAsJsonValue(writer, (Map<String, ?>) map);
      writer.endObject();
      assertEquals("{\"map\":" + expected + "}", writer.toString());
    }
  }

  @ParameterizedTest(name = "test mapping to Map from empty JSON object: {0}")
  @NullSource
  @ValueSource(strings = {"null", "", "{}"})
  void testMappingToMapFromEmptyJsonObject(String json) throws IOException {
    Map<String, Object> parsed = JsonMapper.fromJsonToMap(json);
    assertEquals(emptyMap(), parsed);
  }

  @ParameterizedTest(name = "test mapping to Map from non-object JSON: {0}")
  @ValueSource(strings = {"1", "[1, 2]", " null", "nope"})
  void testMappingToMapFromNonObjectJson(String json) {
    assertThrows(IOException.class, () -> JsonMapper.fromJsonToMap(json));
  }

  @ParameterizedTest(name = "test mapping to Map from an object followed by other content: {0}")
  @ValueSource(strings = {
      "{\"a\":1} x",
      "{\"a\":1}}",
      "{\"a\":1}]",
      "{\"a\":1},",
      "{\"a\":1}{\"b\":2}",
      "{\"a\":1} \u0000"
  })
  void testMappingToMapFromAnObjectFollowedByOtherContent(String json) {
    assertThrows(IOException.class, () -> JsonMapper.fromJsonToMap(json));
  }

  /**
   * Rejected rather than read recursively until the stack overflows.
   */
  @Test
  void testMappingToMapFromDeeplyNestedJson() throws IOException {
    String deep = "{\"ignored\":" + nestedArrays(20_000) + "}";
    assertThrows(IllegalStateException.class, () -> JsonMapper.fromJsonToMap(deep));
    // the object itself is one level
    String deepest = "{\"a\":" + nestedArrays(MAX_DEPTH - 1) + "}";
    assertEquals(1, JsonMapper.fromJsonToMap(deepest).size());
  }

  @ParameterizedTest(name = "test mapping to Map from an object surrounded by whitespace: {0}")
  @ValueSource(strings = {" {\"a\":1}", "{\"a\":1} ", "\n{\"a\":1}\r\n\t"})
  void testMappingToMapFromAnObjectSurroundedByWhitespace(String json) throws IOException {
    assertEquals(singletonMap("a", 1), JsonMapper.fromJsonToMap(json));
  }

  @TableTest({
    "Scenario      | Input                | Expected                         ",
    "null input    |                      | '[]'                             ",
    "empty list    | []                   | '[]'                             ",
    "single value  | [value1]             | '[\"value1\"]'                   ",
    "two values    | [value1, value2]     | '[\"value1\",\"value2\"]'        ",
    "quoted values | [va\"lu\"e1, value2] | '[\"va\\\"lu\\\"e1\",\"value2\"]'"
  })
  @ParameterizedTest(name = "test mapping iterable to JSON array: {0}")
  void testMappingIterableToJsonArray(List<String> input, String expected) throws IOException {
    String json = JsonMapper.toJson(input);
    assertEquals(expected, json);

    List<String> parsed = JsonMapper.fromJsonToList(json);
    assertEquals(input != null ? input : emptyList(), parsed);
  }

  @TableTest({
    "Scenario | Collection       | Expected                 ",
    "null     |                  | '[]'                     ",
    "empty    | []               | '[]'                     ",
    "default  | [value1, value2] | '[\"value1\",\"value2\"]'"
  })
  void testWritingCollectionAsJsonValue(
      @Scenario String ignoredScenario,
      List<String> collection,
      String expected
  ) {
    try (JsonWriter writer = new JsonWriter()) {
      writer.beginObject();
      writer.name("collection");
      JsonMapper.writeAsJsonValue(collection, writer);
      writer.endObject();
      assertEquals("{\"collection\":" + expected + "}", writer.toString());
    }
  }

  @TableTest({
    "Scenario       | Input                | Expected                         ",
    "null input     |                      | '[]'                             ",
    "empty array    | []                   | '[]'                             ",
    "single element | [value1]             | '[\"value1\"]'                   ",
    "two elements   | [value1, value2]     | '[\"value1\",\"value2\"]'        ",
    "escaped quotes | [va\"lu\"e1, value2] | '[\"va\\\"lu\\\"e1\",\"value2\"]'"
  })
  @ParameterizedTest(name = "test mapping array to JSON array: {0}")
  void testMappingArrayToJsonArray(String ignoredScenario, String[] input, String expected)
      throws IOException {
    String json = JsonMapper.toJson(input);
    assertEquals(expected, json);

    String[] parsed = JsonMapper.fromJsonToList(json).toArray(new String[] {});
    assertArrayEquals(input != null ? input : new String[] {}, parsed);
  }

  @TableTest({
    "Scenario | Array            | Expected                 ",
    "null     |                  | '[]'                     ",
    "empty    | []               | '[]'                     ",
    "default  | [value1, value2] | '[\"value1\",\"value2\"]'"
  })
  void testWritingArrayAsJsonValue(
      @Scenario String ignoredScenario,
      String[] array,
      String expected
  ) {
    try (JsonWriter writer = new JsonWriter()) {
      writer.beginObject();
      writer.name("array");
      JsonMapper.writeAsJsonValue(array, writer);
      writer.endObject();
      assertEquals("{\"array\":" + expected + "}", writer.toString());
    }
  }

  @ParameterizedTest(name = "test mapping to List from empty JSON object: {0}")
  @NullSource
  @ValueSource(strings = {"null", "", "[]"})
  void testMappingToListFromEmptyJsonObject(String json) throws IOException {
    List<String> parsed = JsonMapper.fromJsonToList(json);
    assertEquals(emptyList(), parsed);
  }

  @TableTest({
    "Scenario     | input | expected ",
    "null value   |       | ''       ",
    "empty string | ''    | ''       ",
    "\\b          | '\b'  | '\"\\b\"'",
    "\\t          | '\t'  | '\"\\t\"'",
    "\\f          | '\f'  | '\"\\f\"'",
    "a            | 'a'   | '\"a\"'  ",
    "/            | '/'   | '\"\\/\"'"
  })
  @ParameterizedTest(name = "test mapping to JSON string: {0}")
  @MethodSource("testMappingToJsonStringArguments")
  void testMappingToJsonString(@Scenario String ignoredScenario, String input, String expected) {
    String json = JsonMapper.toJson(input);
    assertEquals(expected, json);
  }

  static Stream<Arguments> testMappingToJsonStringArguments() {
    return Stream.of(
        arguments("char #4096", String.valueOf((char) 4096), "\"\\u1000\""),
        arguments("char #256", String.valueOf((char) 256), "\"\\u0100\""),
        arguments("char #128", String.valueOf((char) 128), "\"\\u0080\""),
        arguments("\\n", "\n", "\"\\n\""),
        arguments("\\r", "\r", "\"\\r\""),
        arguments("\"", "\"", "\"\\\"\""),
        arguments("\\", "\\", "\"\\\\\"")
    );
  }

  private static class UnsupportedType {
    @Override
    public String toString() {
      return "toString";
    }
  }

  /**
   * {@code depth} arrays nested in each other, e.g. {@code [[]]} for 2.
   */
  private static String nestedArrays(int depth) {
    StringBuilder json = new StringBuilder(2 * depth);
    for (int i = 0; i < depth; i++) {
      json.append('[');
    }
    for (int i = 0; i < depth; i++) {
      json.append(']');
    }
    return json.toString();
  }
}
