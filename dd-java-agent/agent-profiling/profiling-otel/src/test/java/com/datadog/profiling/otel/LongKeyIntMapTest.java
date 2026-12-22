package com.datadog.profiling.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class LongKeyIntMapTest {

  @Test
  void putGet() {
    LongKeyIntMap map = new LongKeyIntMap(16);
    assertEquals(-1, map.get3(1L, 2L, 3L));

    map.put3(1L, 2L, 3L, 10);
    assertEquals(10, map.get3(1L, 2L, 3L));
    assertEquals(-1, map.get3(1L, 2L, 4L));
    assertEquals(-1, map.get3(0L, 2L, 3L));

    // replacement
    map.put3(1L, 2L, 3L, 11);
    assertEquals(11, map.get3(1L, 2L, 3L));
  }

  @Test
  void anyLongValueIsLegal() {
    LongKeyIntMap map = new LongKeyIntMap(16);
    map.put3(0L, 0L, 0L, 1);
    map.put3(-1L, -1L, -1L, 2);
    map.put3(Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, 3);
    map.put3(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, 4);

    assertEquals(1, map.get3(0L, 0L, 0L));
    assertEquals(2, map.get3(-1L, -1L, -1L));
    assertEquals(3, map.get3(Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE));
    assertEquals(4, map.get3(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE));
  }

  @Test
  void growsBeyondInitialCapacity() {
    LongKeyIntMap map = new LongKeyIntMap(16);
    int count = 10_000;
    for (long i = 0; i < count; i++) {
      map.put3(i, i & 7, -i, (int) i);
    }
    assertEquals(count, map.size());
    for (long i = 0; i < count; i++) {
      assertEquals((int) i, map.get3(i, i & 7, -i));
    }
  }

  @Test
  void clearResetsContents() {
    LongKeyIntMap map = new LongKeyIntMap(16);
    map.put3(1L, 2L, 3L, 5);
    map.clear();
    assertEquals(0, map.size());
    assertEquals(-1, map.get3(1L, 2L, 3L));
  }
}
