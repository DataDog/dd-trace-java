package com.datadog.iast.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import datadog.trace.test.util.DDJavaSpecification;
import java.util.ArrayList;
import java.util.List;
import org.tabletest.junit.TableTest;

class TaintedsTest extends DDJavaSpecification {

  /** List cells cannot hold {@code null} elements, this token stands for one. */
  private static final String NULL_ELEMENT = "null";

  @TableTest({
    "scenario                 | value | stringBuilder | expected",
    "null                     |       | false         | false   ",
    "empty string             | ''    | false         | false   ",
    "string                   | x     | false         | true    ",
    "default string builder   |       | true          | false   ",
    "empty string builder     | ''    | true          | false   ",
    "non empty string builder | x     | true          | true    "
  })
  void canBeTaintedWithCharSequence(String value, boolean stringBuilder, boolean expected) {
    // given
    CharSequence charSequence = charSequence(value, stringBuilder);

    // when
    boolean result = Tainteds.canBeTainted(charSequence);

    // then
    assertEquals(expected, result);
  }

  @TableTest({
    "scenario       | value         | expected",
    "empty          | []            | false   ",
    "null element   | [null]        | false   ",
    "empty element  | ['']          | false   ",
    "single element | [a]           | true    ",
    "mixed elements | [a, null, ''] | true    "
  })
  void canBeTaintedWithArray(List<String> value, boolean expected) {
    // when
    String[] array = withNulls(value).toArray(new String[0]);
    boolean result = Tainteds.canBeTainted(array);

    // then
    assertEquals(expected, result);
  }

  @TableTest({
    "scenario       | value         | expected",
    "empty          | []            | false   ",
    "null element   | [null]        | false   ",
    "empty element  | ['']          | false   ",
    "single element | [a]           | true    ",
    "mixed elements | [a, null, ''] | true    "
  })
  void canBeTaintedWithList(List<String> value, boolean expected) {
    // when
    boolean result = Tainteds.canBeTainted(withNulls(value));

    // then
    assertEquals(expected, result);
  }

  @TableTest({
    "scenario       | value        ",
    "null           |              ",
    "empty          | []           ",
    "null element   | [null]       ",
    "empty element  | ['']         ",
    "single element | [a]          ",
    "mixed elements | [a, null, '']"
  })
  void getTainted(List<String> value) {
    // given
    TaintedObjects taintedObjects = mock(TaintedObjects.class);
    List<String> list = value == null ? null : withNulls(value);

    // when
    TaintedObject result = Tainteds.getTainted(taintedObjects, list);

    // then
    if (list != null) {
      verify(taintedObjects).get(list);
    }
    assertNull(result);
  }

  private static CharSequence charSequence(String value, boolean stringBuilder) {
    if (!stringBuilder) {
      return value;
    }
    return value == null ? new StringBuilder() : new StringBuilder(value);
  }

  private static List<String> withNulls(List<String> values) {
    List<String> result = new ArrayList<>(values.size());
    for (String value : values) {
      result.add(NULL_ELEMENT.equals(value) ? null : value);
    }
    return result;
  }
}
