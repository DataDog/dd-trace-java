package com.datadog.iast.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class HttpHeaderMapTest {

  @Test
  void testAddingKey() {
    // given
    HttpHeaderMap<String> map = new HttpHeaderMap<>();
    String value = "hello";

    // when
    map.put("oRiGiN", value);

    // then
    assertSame(value, map.get("origin"));
  }

  @Test
  void testUpdateKey() {
    // given
    HttpHeaderMap<String> map = new HttpHeaderMap<>();
    String value = "hello";
    String newValue = "hello world!";
    map.put("oRiGiN", value);

    // when
    String result = map.put("origin", newValue);

    // then
    assertSame(value, result);
    assertSame(newValue, map.get("OrIgIn"));
  }

  @Test
  void testRemoveKey() {
    // given
    HttpHeaderMap<String> map = new HttpHeaderMap<>();
    String value = "hello";
    map.put("oRiGiN", value);

    // when
    String result = map.remove("origin");

    // then
    assertSame(value, result);
    assertNull(map.get("origin"));
  }

  @Test
  void testWithSingleBucket() {
    // given
    HttpHeaderMap<String> map = new HttpHeaderMap<>(1);
    List<String> items = new ArrayList<>();
    for (int index = 1; index <= 5; index++) {
      items.add("header-" + index);
    }
    String first = items.get(0);
    String middle = items.get(items.size() >> 1);
    String last = items.get(items.size() - 1);
    int expectedSize = items.size();

    // when
    for (String item : items) {
      map.put(item, item);
    }

    // then
    for (String item : items) {
      assertSame(item, map.get(item));
    }
    assertEquals(expectedSize, map.size());

    // when
    String firstRemoved = map.remove(first);
    expectedSize--;

    // then
    assertSame(first, firstRemoved);
    assertNull(map.get(first));
    assertEquals(expectedSize, map.size());

    // when
    String middleRemoved = map.remove(middle);
    expectedSize--;

    // then
    assertSame(middle, middleRemoved);
    assertNull(map.get(middle));
    assertEquals(expectedSize, map.size());

    // when
    String lastRemoved = map.remove(last);
    expectedSize--;

    // then
    assertSame(last, lastRemoved);
    assertNull(map.get(last));
    assertEquals(expectedSize, map.size());
  }
}
